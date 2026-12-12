#!/usr/bin/env python3
"""Host-only routing, bounds, negative controls and teardown self-checks."""
import importlib.util
from pathlib import Path
import socket
import struct
import tempfile
import unittest

spec = importlib.util.spec_from_file_location('host_relay', Path(__file__).with_name('host-relay.py'))
module = importlib.util.module_from_spec(spec)
spec.loader.exec_module(module)


class RelayTest(unittest.TestCase):
    def test_endpoints_socks_udp_nonce_and_dead_listener(self):
        with tempfile.TemporaryDirectory() as directory:
            relay = module.HostRelay(directory, lifetime=15)
            try:
                for sock in [relay.direct, relay.udp, relay.socks, relay.dead, relay.dead_udp]:
                    self.assertEqual('127.0.0.1', sock.getsockname()[0])
                with socket.create_connection(('127.0.0.1', relay.port), timeout=2) as tcp:
                    for nonce in [b'before-1', b'stable-2']:
                        tcp.sendall(nonce + b'\n')
                        self.assertEqual(b'vpn-proof:' + nonce + b'\n', tcp.recv(128))
                with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as udp:
                    udp.settimeout(1)
                    udp.sendto(b'direct-udp', ('127.0.0.1', relay.port))
                    self.assertEqual(b'vpn-proof:direct-udp\n', udp.recv(128))
                    udp.sendto(b'dead-udp', ('127.0.0.1', relay.dead_port))
                    with self.assertRaises(socket.timeout):
                        udp.recv(128)
                with self.assertRaises(OSError):
                    socket.create_connection(('127.0.0.1', relay.dead_port), timeout=1)
                for command in [1, 3]:
                    with socket.create_connection(('127.0.0.1', relay.socks_port), timeout=2) as tcp:
                        tcp.sendall(b'\x05\x01\x00')
                        self.assertEqual(b'\x05\x00', relay.exact(tcp, 2))
                        header = b'\x00\x00\x00\x01' + socket.inet_aton(module.TEST_ADDRESS) + struct.pack('!H', module.TEST_PORT)
                        tcp.sendall(bytes([5, command]) + header[2:])
                        response = relay.exact(tcp, 10)
                        self.assertEqual(b'\x05\x00\x00\x01', response[:4])
                        if command == 1:
                            tcp.sendall(b'native-tcp\n')
                            self.assertEqual(b'vpn-proof:native-tcp\n', tcp.recv(128))
                        else:
                            with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as udp:
                                udp.settimeout(2)
                                udp.sendto(header + b'native-udp', ('127.0.0.1', struct.unpack('!H', response[8:])[0]))
                                self.assertEqual(header + b'vpn-proof:native-udp\n', udp.recv(256))
                with self.assertRaises(ValueError):
                    relay.reply(b'bad nonce')
                with self.assertRaises(ValueError):
                    relay.reply(b'x' * 97)
            finally:
                relay.close()
            tcp_rows = [e for e in relay.records if e.get('protocol') == 'tcp' and e['event'] == 'payload']
            self.assertEqual(tcp_rows[0]['connection'], tcp_rows[1]['connection'])
            self.assertNotEqual(tcp_rows[0]['connection'], tcp_rows[2]['connection'])
            self.assertEqual(5, len([e for e in relay.records if e['event'] == 'payload']))
            self.assertEqual({'direct', 'socks'}, {e['route'] for e in relay.records if e['event'] == 'payload'})


if __name__ == '__main__':
    unittest.main()
