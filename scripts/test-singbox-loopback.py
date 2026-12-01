#!/usr/bin/env python3
"""Check Android conversions against local sing-box servers and source-client controls.

Requires the debug app/test APKs on an emulator, sing-box, adb and OpenSSL.
Every test destination and proxy stays on the host; no public service is contacted.
"""
import argparse
import base64
import contextlib
import copy
import hashlib
import http.client
import http.server
import json
from pathlib import Path
import shlex
import shutil
import socket
import subprocess
import tempfile
import threading
import time
import urllib.parse


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--sing-box", default=shutil.which("sing-box"))
    parser.add_argument("--adb", default=shutil.which("adb"))
    parser.add_argument("--serial", required=True)
    args = parser.parse_args()
    if not args.sing_box or not args.adb or not args.serial.startswith("emulator-"):
        parser.error("provide sing-box, adb and an explicit emulator serial")
    adb = [args.adb, "-s", args.serial]
    observed, allocated = set(), set()

    class Target(http.server.BaseHTTPRequestHandler):
        def do_HEAD(self):
            observed.add(self.path.removeprefix("/"))
            self.send_response(204)
            self.end_headers()
        do_GET = do_HEAD
        def log_message(self, *_):
            pass

    def port():
        while True:
            with socket.socket() as sock:
                sock.bind(("127.0.0.1", 0))
                value = sock.getsockname()[1]
            if value not in allocated:
                allocated.add(value)
                return value

    with tempfile.TemporaryDirectory(prefix="mihomet-singbox-") as directory, contextlib.ExitStack() as cleanup:
        temp = Path(directory)
        cert, key = temp / "cert.pem", temp / "key.pem"
        subprocess.run(["openssl", "req", "-x509", "-newkey", "rsa:2048", "-nodes", "-days", "1",
                        "-subj", "/CN=fixture.invalid", "-addext", "subjectAltName=DNS:fixture.invalid",
                        "-keyout", str(key), "-out", str(cert)], check=True, capture_output=True)
        target = http.server.ThreadingHTTPServer(("127.0.0.1", 0), Target)
        threading.Thread(target=target.serve_forever, daemon=True).start()
        cleanup.callback(target.server_close)
        cleanup.callback(target.shutdown)
        inbounds, outbounds, controls, clients, endpoints = [], [], [], [], []
        uuid = "11111111-2222-4333-8444-555555555555"
        password = "fixture:p+%2F"
        tls_server = {"enabled": True, "certificate_path": str(cert), "key_path": str(key)}
        tls_client = {"enabled": True, "server_name": "fixture.invalid", "insecure": True}

        def add(name, protocol, transport=None, tls=False):
            listen = port()
            server = {"type": protocol, "tag": name, "listen": "127.0.0.1", "listen_port": listen}
            client = {"type": protocol, "tag": name, "server": "10.0.2.2", "server_port": listen}
            if protocol in ("vless", "vmess"):
                server["users"] = [{"uuid": uuid}]
                client["uuid"] = uuid
                if protocol == "vmess":
                    client["security"] = "auto"
                    client["alter_id"] = 0
            elif protocol == "trojan":
                server["users"] = [{"password": password}]
                client["password"] = password
            elif protocol == "shadowsocks":
                server.update(method="2022-blake3-aes-128-gcm", password=base64.b64encode(bytes(range(16))).decode())
                client.update(method=server["method"], password=server["password"])
            if transport:
                server["transport"] = copy.deepcopy(transport)
                client["transport"] = copy.deepcopy(transport)
            if tls:
                server["tls"], client["tls"] = tls_server, tls_client
            inbounds.append(server)
            add_client(name, client)
            return client

        def add_client(name, client, expect=True, source=None, node=None, destination=None):
            control_port = port()
            control = copy.deepcopy(client)
            control["tag"] = name
            control["server"] = "127.0.0.1"
            outbounds.append(control)
            controls.append((name, control_port, expect, destination))
            inbounds_control.append({"type": "http", "tag": name, "listen": "127.0.0.1", "listen_port": control_port})
            fixture = {"name": name, "config": source or {"outbounds": [client], "route": {"final": client["tag"]}}, "expectSuccess": expect}
            if node:
                fixture["node"] = node
            if destination:
                fixture["destination"] = destination
            clients.append(fixture)

        inbounds_control = []
        add("sb-vless-tcp", "vless")
        add("sb-vless-ws", "vless", {"type": "ws", "path": "/socket+", "headers": {"Host": "front.invalid"}})
        add("sb-vless-grpc", "vless", {"type": "grpc", "service_name": "fixture"})
        add("sb-vless-upgrade", "vless", {"type": "httpupgrade", "path": "/upgrade", "host": "front.invalid"})
        trojan = add("sb-trojan-tls", "trojan", tls=True)
        add("sb-trojan-ws", "trojan", {"type": "ws", "path": "/socket"}, tls=True)
        add("sb-trojan-grpc", "trojan", {"type": "grpc", "service_name": "fixture"}, tls=True)
        add("sb-trojan-upgrade", "trojan", {"type": "httpupgrade", "path": "/upgrade"}, tls=True)
        add("sb-vmess-ws", "vmess", {"type": "ws", "path": "/vmess"})
        add("sb-ss2022", "shadowsocks")
        invalid = copy.deepcopy(trojan)
        invalid["tag"] = "sb-tls-invalid"
        invalid["tls"]["insecure"] = False
        # Deep-copy the shared TLS dictionary before changing this client's verification.
        add_client("sb-tls-invalid", invalid, expect=False)
        uri_client = copy.deepcopy(trojan)
        uri_client["tls"] = dict(tls_client, insecure=True)
        uri_client["tag"] = "uri-trojan"
        uri = f"trojan://{urllib.parse.quote(password, safe='')}@10.0.2.2:{trojan['server_port']}?sni=fixture.invalid&insecure=1#uri-trojan"
        add_client("uri-trojan", uri_client, source=uri)

        pin = hashlib.sha256(subprocess.check_output(["openssl", "x509", "-in", str(cert), "-outform", "DER"])).hexdigest()
        pinned = copy.deepcopy(trojan)
        pinned["tag"] = "uri-trojan-pin"
        pinned["tls"] = {"enabled": True, "server_name": "fixture.invalid", "certificate": cert.read_text()}
        add_client("uri-trojan-pin", pinned, source=uri.replace("#uri-trojan", f"&pcs={pin}#uri-trojan-pin"))
        bad_pin = copy.deepcopy(trojan)
        bad_pin["tag"] = "uri-trojan-bad-pin"
        bad_pin["tls"] = {"enabled": True, "server_name": "fixture.invalid"}
        add_client("uri-trojan-bad-pin", bad_pin, expect=False,
                   source=uri.replace("#uri-trojan", f"&pcs={'00' * 32}#uri-trojan-bad-pin"))

        def wg_key():
            private = subprocess.check_output(["openssl", "genpkey", "-algorithm", "X25519", "-outform", "DER"])[-32:]
            # Rebuild a PKCS8 X25519 key to derive its matching public key using OpenSSL.
            der = bytes.fromhex("302e020100300506032b656e04220420") + private
            public = subprocess.check_output(["openssl", "pkey", "-inform", "DER", "-pubout", "-outform", "DER"], input=der)[-32:]
            return base64.b64encode(private).decode(), base64.b64encode(public).decode()

        private, public = wg_key()
        peers = []
        for index in (1, 2):
            server_private, server_public = wg_key()
            listen = port()
            psk = base64.b64encode(bytes(range(32))).decode()
            endpoints.append({"type": "wireguard", "tag": f"server-wg-{index}", "system": False,
                              "address": [f"10.99.{index}.1/24"], "private_key": server_private, "listen_port": listen,
                              "peers": [{"public_key": public, "pre_shared_key": psk, "allowed_ips": ["10.98.0.2/32"]}]})
            peers.append({"address": "127.0.0.1", "port": listen, "public_key": server_public,
                          "pre_shared_key": psk, "allowed_ips": [f"10.99.{index}.1/32"]})
        wg_conf = f"[Interface]\nPrivateKey = {private}\nAddress = 10.98.0.2/32\n"
        for peer in peers:
            wg_conf += (f"[Peer]\nPublicKey = {peer['public_key']}\nPresharedKey = {peer['pre_shared_key']}\n"
                        f"Endpoint = 10.0.2.2:{peer['port']}\nAllowedIPs = {','.join(peer['allowed_ips'])}\n")
        endpoints_control = [{"type": "wireguard", "tag": "client-wg", "system": False,
                              "address": ["10.98.0.2/32"], "private_key": private, "peers": peers}]
        for index in (1, 2):
            name = f"wg-peer-{index}"
            control_port = port()
            destination = f"http://10.99.{index}.1:{target.server_port}"
            inbounds_control.append({"type": "http", "tag": name, "listen": "127.0.0.1", "listen_port": control_port})
            controls.append((name, control_port, True, destination))
            clients.append({"name": name, "node": "WireGuard", "config": wg_conf, "destination": destination})

        add("sb-vless-h2", "vless", {"type": "http", "path": "/h2"}, tls=True)
        # The pinned Android core deadlocks on this HTTP/2 exchange; source control succeeds.
        clients[-1]["expectImport"] = False

        def start(label, config):
            config_path = temp / f"{label}.json"
            config_path.write_text(json.dumps(config))
            checked = subprocess.run([args.sing_box, "check", "-c", str(config_path)], capture_output=True, text=True)
            if checked.returncode:
                raise RuntimeError(f"{label} source config invalid: {checked.stderr}")
            log = cleanup.enter_context((temp / f"{label}.log").open("w+"))
            process = subprocess.Popen([args.sing_box, "run", "-c", str(config_path)], stdout=log, stderr=subprocess.STDOUT)
            def stop():
                process.terminate()
                try:
                    process.wait(timeout=5)
                except subprocess.TimeoutExpired:
                    process.kill()
                    process.wait()
            cleanup.callback(stop)
            return process, log

        _, server_log = start("server", {"log": {"level": "warn"}, "inbounds": inbounds, "endpoints": endpoints,
            "outbounds": [{"type": "direct", "tag": "direct"}],
            "route": {"rules": [{"ip_cidr": ["10.99.1.1/32", "10.99.2.1/32"], "action": "route-options", "override_address": "127.0.0.1"}], "final": "direct"}})
        control_rules = [{"inbound": [name], "outbound": "client-wg" if name.startswith("wg-") else name} for name, *_ in controls]
        control_process, control_log = start("controls", {"log": {"level": "warn"}, "inbounds": inbounds_control,
            "outbounds": outbounds, "endpoints": endpoints_control, "route": {"rules": control_rules}})
        for name, listen, expect, destination in controls:
            deadline = time.monotonic() + 10
            while True:
                try:
                    with socket.create_connection(("127.0.0.1", listen), timeout=.2):
                        break
                except OSError:
                    if control_process.poll() is not None or time.monotonic() > deadline:
                        raise RuntimeError("Source control listener did not start")
                    time.sleep(.1)
            connection = http.client.HTTPConnection("127.0.0.1", listen, timeout=12)
            try:
                connection.request("GET", f"{destination or f'http://127.0.0.1:{target.server_port}'}/control-{name}")
                response = connection.getresponse()
                success = response.status == 204 and f"control-{name}" in observed
                response.read()
                if success != expect:
                    for log in (server_log, control_log):
                        log.flush(); log.seek(0); print(log.read()[-5000:])
                    raise RuntimeError(f"Source-client control mismatch: {name}, HTTP {response.status}")
            finally:
                connection.close()
        observed.clear()
        fixture = temp / "clients.json"
        fixture.write_text(json.dumps({"destination": f"http://127.0.0.1:{target.server_port}", "clients": clients}))
        remote = "/data/local/tmp/mihomet-singbox-clients.json"
        cleanup.callback(lambda: subprocess.run(adb + ["shell", f"rm -f {shlex.quote(remote)}"], capture_output=True))
        cleanup.callback(lambda: subprocess.run(adb + ["shell", "run-as org.mihomet.app rm -f cache/singbox-loopback.json"], capture_output=True))
        subprocess.run(adb + ["push", str(fixture), remote], check=True, capture_output=True)
        subprocess.run(adb + ["shell", f"run-as org.mihomet.app cp {shlex.quote(remote)} cache/singbox-loopback.json"], check=True, capture_output=True)
        result = subprocess.run(adb + ["shell", "am instrument -w -e class org.mihomet.app.XrayLoopbackInstrumentedTest "
            "-e xrayLoopbackFixture singbox-loopback.json org.mihomet.app.test/androidx.test.runner.AndroidJUnitRunner"], check=True, capture_output=True, text=True)
        print(result.stdout)
        expected = {client["name"] for client in clients if client.get("expectSuccess", True) and client.get("expectImport", True)}
        if "OK (1 test)" not in result.stdout or observed != expected:
            for log in (server_log, control_log):
                log.flush(); log.seek(0); print(log.read()[-5000:])
            raise RuntimeError(f"Android wire test mismatch: missing={sorted(expected - observed)}, unexpected={sorted(observed - expected)}")
        rejected_tls = sum(not client.get("expectSuccess", True) for client in clients)
        rejected_imports = sum(not client.get("expectImport", True) for client in clients)
        print(f"Verified {len(expected)} Android requests, {rejected_tls} TLS failures, {rejected_imports} explicit conversion rejections and {len(controls)} source-client controls.")


if __name__ == "__main__":
    main()
