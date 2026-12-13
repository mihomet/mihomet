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
    def __init__(self, output, lifetime=420, profile_routes=False):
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
        self.entry = self.bind(socket.SOCK_STREAM) if profile_routes else None
        self.chain_ports = set()
        self.dead = self.bind(socket.SOCK_STREAM, listen=False)
        self.dead_port = self.dead.getsockname()[1]
        self.dead_udp = self.bind(socket.SOCK_DGRAM, self.dead_port)
        self.config = {'host': HOST_ALIAS, 'port': self.port, 'socksPort': self.socks_port,
                       'deadPort': self.dead_port, 'testAddress': TEST_ADDRESS,
                       'testPort': TEST_PORT, 'bind': '127.0.0.1', 'lifetimeSeconds': lifetime}
        if self.entry:
            self.config['entryPort'] = self.entry.getsockname()[1]
            self.spawn(self.accept, self.entry, 'entry')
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
            while route in ('entry', 'socks', 'chain'):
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
                    self.record(event='associate', route=route, peer=peer, destination=destination,
                                relayPort=association.getsockname()[1])
                    if route == 'chain':
                        with self.lock:
                            self.chain_ports.add(association.getsockname()[1])
                    self.spawn(self.datagrams, association, route)
                    client.sendall(b'\x05\x00\x00\x01' + socket.inet_aton(HOST_ALIAS) + struct.pack('!H', association.getsockname()[1]))
                    while not self.stop.is_set():
                        try:
                            if not client.recv(1):
                                break
                        except socket.timeout:
                            continue
                    return
                if route == 'entry' and command == 1 and (address, port) == (HOST_ALIAS, self.socks_port):
                    # Emulate only our own second hop. Demand a complete nested SOCKS handshake.
                    self.record(event='hop', route=route, destination=destination, connection=connection_id)
                    client.sendall(b'\x05\x00\x00\x01' + socket.inet_aton(HOST_ALIAS) + struct.pack('!H', self.socks_port))
                    route = 'chain'
                    continue
                if command != 1 or route == 'entry' or not self.permitted(address, port):
                    client.sendall(b'\x05\x02\x00\x01' + b'\x00' * 6)
                    self.record(event='rejected-destination', destination=destination, route=route)
                    return
                client.sendall(b'\x05\x00\x00\x01' + socket.inet_aton(HOST_ALIAS) + struct.pack('!H', self.socks_port))
                break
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
                if route == 'chain':
                    with self.lock:
                        self.chain_ports.discard(association.getsockname()[1])
                association.close()
            client.close()
            with self.lock:
                self.clients.discard(client)

    def permitted(self, address, port):
        return (address, port) == (TEST_ADDRESS, TEST_PORT) or (self.entry is not None and (address, port) == (HOST_ALIAS, self.port))

    def datagrams(self, sock, socks):
        while not self.stop.is_set():
            try:
                data, peer = sock.recvfrom(256)
                header = b''
                destination = f'{HOST_ALIAS}:{self.port}'
                route = 'direct'
                if socks == 'chain':
                    raise ValueError('Missing outer UDP hop')
                for layer in range(2 if socks == 'entry' else int(bool(socks))):
                    if len(data) < 10 or data[:4] != b'\x00\x00\x00\x01':
                        raise ValueError('Invalid SOCKS datagram')
                    address = socket.inet_ntoa(data[4:8])
                    port = struct.unpack('!H', data[8:10])[0]
                    if socks == 'entry' and layer == 0:
                        with self.lock:
                            if address != HOST_ALIAS or port not in self.chain_ports:
                                raise ValueError('Unknown inner UDP relay')
                    elif not self.permitted(address, port):
                        raise ValueError('Non-synthetic UDP destination')
                    header, data = header + data[:10], data[10:]
                    route = 'chain' if layer else 'socks'
                    destination = f'{address}:{port}'
                response, nonce = self.reply(data)
                self.record(event='payload', route=route, protocol='udp',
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
        if self.entry:
            self.entry.close()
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


def check_profile_routes(path, relay, api, core_sha):
    """Correlate app results with the actual outer/inner SOCKS frames seen on the host."""
    proof = json.loads(path.read_text())
    assert proof['api'] == api and proof['imageSha256'] == core_sha
    assert proof['complete'] and proof['restored'] and proof['responsesOk'] and not proof['failures']
    assert len(set(proof['uids'])) == 2 and proof['vpnUid'] not in proof['uids']
    cases = {'before': ('direct', 'direct'), 'after': ('direct', 'direct'), 'forward': ('socks', 'chain'),
             'reverse': ('chain', 'socks'), 'excluded': ('direct', 'blocked'), 'group': ('socks', 'direct'),
             'udp': ('tcp-only', 'direct'), 'remove': ('direct', 'chain')}
    if api >= 29:
        cases['unknown'] = ('blocked', 'blocked')
    sessions = proof['sessions']
    assert len(sessions) == len(cases) - 2 and {s['label'] for s in sessions} == set(cases) - {'before', 'after'}
    for session in sessions:
        assert session['stopped'] and session['tunAfter'] == 0 and session['tunFds'] > 0
        assert session['ownerSocket'] == (api >= 29) and session['fault'] == (session['label'] == 'unknown')
        if session['label'] == 'remove':
            assert session['automaticStop'] and session['removedOwner'] == 'org.mihomet.coreintegration.peer'
    requests = {r['id']: r for r in proof['requests']}
    assert len(requests) == len(proof['requests']) == len(cases) * 4
    expected = {}
    for label, actions in cases.items():
        for index, action in enumerate(actions):
            for protocol in ('tcp', 'udp'):
                route = ('socks' if protocol == 'tcp' else 'blocked') if action == 'tcp-only' else action
                nonce = f'{label}-{index}-{protocol}'
                row = requests[nonce]
                assert row['created'] and row['attempted'] and row['protocol'] == protocol
                assert row['uid'] == proof['uids'][index] and row['package'] == 'org.mihomet.coreintegration.' + ('probe', 'peer')[index]
                if route == 'blocked':
                    assert row['status'] == -1 and row['kind'] in ('network_io', 'network_eof') and not row['body']
                else:
                    assert row['status'] == 200 and row['body'] == 'vpn-proof:' + nonce
                    expected[nonce] = route
    traffic = [r for r in relay.records if r['event'] == 'payload']
    assert all(r['destination'] == f'{HOST_ALIAS}:{relay.port}' and r['nonce'].endswith('-' + r['protocol']) for r in traffic)
    actual = {r['nonce']: r['route'] for r in traffic}
    assert len(traffic) == len(expected) and actual == expected, (actual, expected)
    assert not any(r['event'].startswith('rejected') for r in relay.records)
    (path.parent/'routes.json').write_text(json.dumps({'observed': actual, 'blocked': sorted(set(requests) - set(actual))}, indent=2) + '\n')
