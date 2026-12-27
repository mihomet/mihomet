"""One name, three distinct answers. No cross-selection cache reuse."""
import http.client
import json
import pathlib
import secrets
import socket
import struct
import subprocess
import tempfile
import threading
import time
from contextlib import ExitStack


def answer(sock, number):
    while True:
        try:
            packet, client = sock.recvfrom(4096)
        except OSError:
            return
        end = packet.index(b'\0', 12) + 5
        record = b'\xc0\x0c' + struct.pack('!HHIH', 1, 1, 60, 4) + bytes([192, 0, 2, number])
        sock.sendto(packet[:2] + struct.pack('!HHHHH', 0x8180, 1, 1, 0, 0) + packet[12:end] + record, client)


with ExitStack() as stack, tempfile.TemporaryDirectory() as work:
    def udp():
        sock = stack.enter_context(socket.socket(socket.AF_INET, socket.SOCK_DGRAM))
        sock.bind(("127.0.0.1", 0))
        return sock

    def upstream(number):
        sock = udp()
        threading.Thread(target=answer, args=(sock, number), daemon=True).start()
        return f"udp://127.0.0.1:{sock.getsockname()[1]}#DIRECT"

    def branch(number):
        return {"xray-ipv4-only": number == 3, "hosts": {"fixed.test": [f"192.0.2.{10+number}", "2001:db8::2"]}, "nameserver": [primary], "nameserver-policy": {"rule-set:chosen": upstream(number)}, "xray-default-index": 0}

    # Synthetic protobuf GeoSiteList with one Full match. CN is required by core verification.
    def field(key, value):
        assert len(value) < 128
        return bytes([key, len(value)]) + value

    def site(label, host):
        domain = b'\x08\x03' + field(18, host)
        return field(10, field(10, label) + field(18, domain))

    pathlib.Path(work, "GeoSite.dat").write_bytes(site(b"CN", b"unused.test") + site(b"FIXTURE", b"geo.test"))
    primary = upstream(1)
    listener = udp()
    addr = listener.getsockname()
    listener.close()
    with socket.socket() as sock:
        sock.bind(("127.0.0.1", 0))
        api = sock.getsockname()[1]
    secret = secrets.token_hex(24)
    config = {
        "external-controller": f"127.0.0.1:{api}", "secret": secret,
        "proxies": [{"name": n, "type": "direct"} for n in ("east", "west")],
        "proxy-groups": [{"name": "choice", "type": "select", "proxies": ["DIRECT", "east", "west"]}],
        "sub-rules": {"east": ["MATCH,east"], "west": ["MATCH,west"]},
        "rules": ["XRAY-SCOPE,choice,REJECT", "MATCH,DIRECT"],
        "rule-providers": {"chosen": {"type": "inline", "behavior": "classical", "payload": ["DOMAIN,shared.test", "GEOSITE,fixture"]}},
        "hosts": {"fixed.test": ["192.0.2.11"], "base.test": ["192.0.2.20"]},
        "ipv6": True, "dns": {"ipv6": True, "xray-ipv4-only": True, "enable": True, "listen": f"127.0.0.1:{addr[1]}", "enhanced-mode": "redir-host",
                "nameserver": [primary], "xray-scopes": {"east": branch(2), "west": branch(3)}},
    }
    pathlib.Path(work, "config.yaml").write_text(json.dumps(config))
    core = subprocess.Popen(["interop-mihomo/route-core", "-d", work])
    try:
        for _ in range(100):
            try:
                socket.create_connection(("127.0.0.1", api), .1).close()
                break
            except OSError:
                time.sleep(.05)
        client = udp()
        client.settimeout(2)
        for i, (name, want) in enumerate([("DIRECT", 1), ("east", 2), ("west", 3), ("east", 2), ("DIRECT", 1)]):
            conn = http.client.HTTPConnection("127.0.0.1", api, timeout=3)
            conn.request("PUT", "/proxies/choice", json.dumps({"name": name}),
                         {"Authorization": "Bearer " + secret, "Content-Type": "application/json"})
            assert conn.getresponse().status == 204
            conn.close()
            for domain, answer_ip in [(b"shared", want), (b"geo", want), (b"other", 1), (b"fixed", want + 10), (b"base", 20 if want == 1 else 1)]:
                query = struct.pack("!HHHHHHB", i, 256, 1, 0, 0, 0, len(domain)) + domain + b"\x04test\0\0\x01\0\x01"
                client.sendto(query, addr)
                data, source = client.recvfrom(4096)
                assert source == addr and data[:2] == query[:2] and data[-4:] == bytes([192, 0, 2, answer_ip]), (name, domain, data)
            query = struct.pack("!HHHHHH", i, 256, 1, 0, 0, 0) + b"\x05fixed\x04test\0\0\x1c\0\x01"
            client.sendto(query, addr)
            data, source = client.recvfrom(4096)
            assert data[6:8] == struct.pack("!H", int(name == "east")), (name, data)
            if name == "east":
                assert data[-16:] == socket.inet_pton(socket.AF_INET6, "2001:db8::2")
    finally:
        core.terminate()
        core.wait(timeout=5)
