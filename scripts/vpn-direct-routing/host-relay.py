#!/usr/bin/env python3
"""Bounded loopback-only endpoint and synthetic SOCKS5 upstream; never dials out."""
import contextlib
import json
from pathlib import Path
import re
import socket
import struct
import threading
import time

HOST_ALIAS = '10.0.2.2'
TEST_ADDRESS = '203.0.113.42'
TEST_PORT = 19808
MAX_REQUESTS = 512


class HostRelay:
    def __init__(self, output, lifetime=420):
        assert 0 < lifetime <= 600
        self.output = Path(output)
        self.output.mkdir(parents=True, exist_ok=True)
        self.deadline = time.monotonic() + lifetime
        self.stop = threading.Event()
        self.lock = threading.Lock()
        self.clients = set()
        self.threads = []
        self.records = []
        self.next_connection = 0
        self.closed = False
        self.direct = self.bind(socket.SOCK_STREAM)
        self.port = self.direct.getsockname()[1]
        self.udp = self.bind(socket.SOCK_DGRAM, self.port)
        self.socks = self.bind(socket.SOCK_STREAM)
        self.socks_port = self.socks.getsockname()[1]
        # Retain a bound but non-listening TCP socket and its UDP counterpart:
        # the dead endpoint cannot accidentally be claimed by another process.
        self.dead = self.bind(socket.SOCK_STREAM, listen=False)
        self.dead_port = self.dead.getsockname()[1]
        self.dead_udp = self.bind(socket.SOCK_DGRAM, self.dead_port)
        self.config = {'host': HOST_ALIAS, 'port': self.port, 'socksPort': self.socks_port,
                       'deadPort': self.dead_port, 'testAddress': TEST_ADDRESS,
                       'testPort': TEST_PORT, 'bind': '127.0.0.1', 'lifetimeSeconds': lifetime}
        (self.output / 'relay-config.json').write_text(json.dumps(self.config, indent=2) + '\n')
        self.spawn(self.accept, self.direct, 'direct')
        self.spawn(self.accept, self.socks, 'socks')
        self.spawn(self.datagrams, self.udp, False)
        self.spawn(self.expire)

    @staticmethod
    def bind(kind, port=0, listen=True):
        sock = socket.socket(socket.AF_INET, kind)
        sock.bind(('127.0.0.1', port))
        sock.settimeout(.25)
        if kind == socket.SOCK_STREAM and listen:
            sock.listen(16)
        return sock

    def spawn(self, target, *args):
        thread = threading.Thread(target=target, args=args, daemon=True)
        with self.lock:
            self.threads.append(thread)
        thread.start()

    def record(self, **fields):
        with self.lock:
            if len(self.records) >= MAX_REQUESTS:
                self.stop.set()
                raise RuntimeError('Relay receipt bound exceeded')
            event = {'at': time.time(), **fields}
            self.records.append(event)
            with (self.output / 'relay.jsonl').open('a') as stream:
                stream.write(json.dumps(event, sort_keys=True) + '\n')

    def expire(self):
        self.stop.wait(max(0, self.deadline - time.monotonic()))
        self.stop.set()
        # The owner closes and joins in finally; expiry also bounds blocked peers.
        with self.lock:
            for client in self.clients:
                with contextlib.suppress(OSError):
                    client.shutdown(socket.SHUT_RDWR)

    def accept(self, listener, route):
        while not self.stop.is_set():
            try:
                client, peer = listener.accept()
            except socket.timeout:
                continue
            except OSError:
                break
            with self.lock:
                if len(self.clients) >= 16:
                    client.close()
                    continue
                self.clients.add(client)
                self.next_connection += 1
                connection_id = self.next_connection
            client.settimeout(6)
            self.spawn(self.connection, client, peer, route, connection_id)

    @staticmethod
    def exact(client, count):
        data = b''
        while len(data) < count:
            part = client.recv(count - len(data))
            if not part:
                raise EOFError('Peer closed')
            data += part
        return data

    @staticmethod
    def reply(payload):
        token = payload.decode('ascii').strip()
        if not re.fullmatch(r'[A-Za-z0-9_-]{1,96}', token):
            raise ValueError('Invalid bounded synthetic nonce')
        return ('vpn-proof:' + token + '\n').encode('ascii'), token

    def connection(self, client, peer, route, connection_id):
        association = None
        try:
            destination = f'{HOST_ALIAS}:{self.port}'
            if route == 'socks':
                version, count = self.exact(client, 2)
                methods = self.exact(client, count)
                if version != 5 or 0 not in methods:
                    raise ValueError('Only unauthenticated SOCKS5 is supported')
                client.sendall(b'\x05\x00')
                version, command, reserved, family = self.exact(client, 4)
                if (version, reserved, family) != (5, 0, 1):
                    raise ValueError('Only bounded IPv4 SOCKS requests supported')
                address = socket.inet_ntoa(self.exact(client, 4))
                port = struct.unpack('!H', self.exact(client, 2))[0]
                destination = f'{address}:{port}'
                if command == 3:
                    association = self.bind(socket.SOCK_DGRAM)
                    client.sendall(b'\x05\x00\x00\x01' + socket.inet_aton(HOST_ALIAS) + struct.pack('!H', association.getsockname()[1]))
                    self.record(event='associate', route=route, peer=peer, destination=destination,
                                relayPort=association.getsockname()[1])
                    self.spawn(self.datagrams, association, True)
                    while not self.stop.is_set():
                        try:
                            if not client.recv(1):
                                break
                        except socket.timeout:
                            continue
                    return
                if command != 1 or (address, port) != (TEST_ADDRESS, TEST_PORT):
                    client.sendall(b'\x05\x02\x00\x01' + b'\x00' * 6)
                    self.record(event='rejected-destination', destination=destination, route=route)
                    return
                client.sendall(b'\x05\x00\x00\x01' + socket.inet_aton(HOST_ALIAS) + struct.pack('!H', self.socks_port))
            pending = b''
            while not self.stop.is_set():
                chunk = client.recv(128)
                if not chunk:
                    break
                pending += chunk
                if len(pending) > 128:
                    raise ValueError('Payload exceeds bound')
                if b'\n' in pending:
                    payload, pending = pending.split(b'\n', 1)
                    response, nonce = self.reply(payload)
                    self.record(event='payload', route=route, protocol='tcp', nonce=nonce,
                                destination=destination, peer=peer, connection=connection_id)
                    client.sendall(response)
        except (OSError, ValueError, EOFError) as error:
            if not self.stop.is_set():
                self.record(event='connection-ended', route=route, error=type(error).__name__)
        finally:
            if association:
                association.close()
            client.close()
            with self.lock:
                self.clients.discard(client)

    def datagrams(self, sock, socks):
        while not self.stop.is_set():
            try:
                data, peer = sock.recvfrom(256)
                header = b''
                destination = f'{HOST_ALIAS}:{self.port}'
                if socks:
                    if len(data) < 10 or data[:4] != b'\x00\x00\x00\x01':
                        raise ValueError('Invalid SOCKS datagram')
                    address = socket.inet_ntoa(data[4:8])
                    port = struct.unpack('!H', data[8:10])[0]
                    if (address, port) != (TEST_ADDRESS, TEST_PORT):
                        raise ValueError('Non-synthetic UDP destination')
                    header, data = data[:10], data[10:]
                    destination = f'{address}:{port}'
                response, nonce = self.reply(data)
                self.record(event='payload', route='socks' if socks else 'direct', protocol='udp',
                            nonce=nonce, destination=destination, peer=peer)
                sock.sendto(header + response, peer)
            except socket.timeout:
                continue
            except ValueError as error:
                self.record(event='rejected-datagram', error=str(error))
            except OSError:
                break

    def close(self):
        if self.closed:
            return
        self.closed = True
        self.stop.set()
        for sock in [self.direct, self.udp, self.socks, self.dead, self.dead_udp]:
            sock.close()
        with self.lock:
            clients = list(self.clients)
        for client in clients:
            with contextlib.suppress(OSError):
                client.shutdown(socket.SHUT_RDWR)
        deadline = time.monotonic() + 8
        while time.monotonic() < deadline:
            with self.lock:
                alive = [thread for thread in self.threads if thread.is_alive()]
            if not alive:
                break
            for thread in alive:
                thread.join(timeout=.1)
        with self.lock:
            result = {'closed': True, 'clientsRemaining': len(self.clients),
                      'threadsRemaining': sum(t.is_alive() for t in self.threads),
                      'records': len(self.records), 'boundOnlyLoopback': True}
        (self.output / 'relay-teardown.json').write_text(json.dumps(result, indent=2) + '\n')
        assert result['clientsRemaining'] == result['threadsRemaining'] == 0, result
