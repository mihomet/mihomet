#!/usr/bin/env python3
"""Exercise Android's converter + bundled Mihomo against an isolated local Xray.

Requires a booted emulator with the debug app/test APKs installed, Python 3,
OpenSSL and Xray. No subscription, external proxy or root access is used.
"""

import argparse
import base64
import contextlib
import http.client
import http.server
import hashlib
import json
import copy
from pathlib import Path
import re
import shlex
import shutil
import socket
import ssl
import subprocess
import tempfile
import threading
import time
import urllib.parse


def mldsa65_pair(xray):
    output = subprocess.check_output([xray, "mldsa65"], text=True)
    match = re.fullmatch(r"Seed: ([A-Za-z0-9_-]{43})\nVerify: ([A-Za-z0-9_-]{2603})\n?", output)
    if not match:
        raise RuntimeError("Xray mldsa65 must provide a seed and verification key")
    for value, size in zip(match.groups(), (32, 1952)):
        decoded = base64.urlsafe_b64decode(value + "=")
        if len(decoded) != size or base64.urlsafe_b64encode(decoded).rstrip(b"=").decode() != value:
            raise RuntimeError("Invalid Xray ML-DSA-65 key encoding")
    return match.groups()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--xray", default=shutil.which("xray"), help="Xray executable")
    parser.add_argument("--adb", default=shutil.which("adb"), help="adb executable")
    parser.add_argument("--serial", required=True, help="target emulator serial")
    parser.add_argument("--preview", action="store_true", help="use the separate Mihomet Preview package")
    parser.add_argument("--require-reality-mldsa65", action="store_true",
                        help="require native provider signature verification instead of the legacy pin's pqv loss")
    parser.add_argument("--check-converted-mldsa65", action="store_true",
                        help="also exercise a client that supports signed REALITY in URI and Xray JSON")
    parser.add_argument("--check-mixed-reality", action="store_true",
                        help="verify partial import, explicit selection and empty providers with invalid pqv")
    args = parser.parse_args()
    if not args.xray or not args.adb or not re.fullmatch(r"emulator-\d+", args.serial):
        parser.error("provide --xray, --adb and an explicit emulator serial")
    if args.check_converted_mldsa65 and not args.require_reality_mldsa65:
        parser.error("--check-converted-mldsa65 requires --require-reality-mldsa65")
    if args.check_mixed_reality and not args.check_converted_mldsa65:
        parser.error("--check-mixed-reality requires --check-converted-mldsa65")
    adb = [args.adb, "-s", args.serial]
    package = "org.mihomet.app.preview" if args.preview else "org.mihomet.app"

    def shell(command, **kwargs):
        return subprocess.run(adb + ["shell", command], check=True, **kwargs)

    observed = set()
    subscriptions = {}
    fetched = set()

    class Target(http.server.BaseHTTPRequestHandler):
        def do_HEAD(self):
            observed.add(self.path.removeprefix("/"))
            self.send_response(204)
            self.end_headers()

        def do_GET(self):
            if self.path in subscriptions:
                fetched.add(self.path)
                body = subscriptions[self.path].encode()
                self.send_response(200)
                self.send_header("Content-Type", "text/plain")
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                self.wfile.write(body)
            else:
                self.do_HEAD()

        def log_message(self, *_):
            pass

    allocated_ports = set()

    def free_port():
        while True:
            with socket.socket() as sock:
                sock.bind(("127.0.0.1", 0))
                port = sock.getsockname()[1]
            # Xray binds later; keep separate fixture transports on distinct ports.
            if port not in allocated_ports:
                allocated_ports.add(port)
                return port

    with tempfile.TemporaryDirectory(prefix="mihomet-xray-loopback-") as directory, contextlib.ExitStack() as cleanup:
        temp = Path(directory)
        cert, key = temp / "cert.pem", temp / "key.pem"
        ca_cert, ca_key = temp / "ca.pem", temp / "ca.key"
        csr, ext = temp / "leaf.csr", temp / "leaf.ext"
        subprocess.run(["openssl", "req", "-x509", "-newkey", "rsa:2048", "-nodes", "-days", "1",
                        "-subj", "/CN=Mihomet fixture CA", "-keyout", str(ca_key), "-out", str(ca_cert)], check=True, capture_output=True)
        subprocess.run(["openssl", "req", "-new", "-newkey", "rsa:2048", "-nodes", "-subj", "/CN=fixture.invalid",
                        "-keyout", str(key), "-out", str(csr)], check=True, capture_output=True)
        extensions = "subjectAltName=DNS:fixture.invalid,DNS:certificate.fixture.invalid\nbasicConstraints=CA:FALSE\n"
        if args.require_reality_mldsa65:
            # REALITY fits its signed certificate into the target's TLS Certificate record.
            # Give the local target room for the extra ML-DSA-65 signature.
            extensions += "1.3.6.1.4.1.57264.1=DER:" + "00" * 4096 + "\n"
        ext.write_text(extensions)
        subprocess.run(["openssl", "x509", "-req", "-in", str(csr), "-CA", str(ca_cert), "-CAkey", str(ca_key),
                        "-CAcreateserial", "-days", "1", "-extfile", str(ext), "-out", str(cert)], check=True, capture_output=True)
        def certificate_pin(path):
            der = subprocess.check_output(["openssl", "x509", "-in", str(path), "-outform", "DER"])
            return hashlib.sha256(der).hexdigest()
        leaf_pin, ca_pin = certificate_pin(cert), certificate_pin(ca_cert)
        cert.write_text(cert.read_text() + ca_cert.read_text())
        target = http.server.ThreadingHTTPServer(("127.0.0.1", 0), Target)
        fallback = http.server.ThreadingHTTPServer(("127.0.0.1", 0), Target)
        tls = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
        tls.minimum_version = ssl.TLSVersion.TLSv1_3
        tls.set_ecdh_curve("X25519")
        tls.set_alpn_protocols(["h2", "http/1.1"])
        tls.load_cert_chain(cert, key)
        fallback.socket = tls.wrap_socket(fallback.socket, server_side=True)
        for server in (target, fallback):
            threading.Thread(target=server.serve_forever, daemon=True).start()
            cleanup.callback(server.server_close)
            cleanup.callback(server.shutdown)

        inbound, clients, ports = [], [], []
        uuid = "11111111-2222-4333-8444-555555555555"
        client_tls = {"security": "tls", "tlsSettings": {"serverName": "fixture.invalid", "allowInsecure": True}}
        server_tls = {"security": "tls", "tlsSettings": {"rejectUnknownSni": True,
                      "certificates": [{"certificateFile": str(cert), "keyFile": str(key)}]}}

        def add(name, protocol, stream, server_stream=None, flat=False, expect_success=True, requires_tfo=False, expect_import=True):
            port = free_port()
            ports.append(port)
            users = [{"id": uuid, "encryption": "none"}] if protocol == "vless" else [{"id": uuid}]
            server_settings = {"clients": [{"id": uuid}]} if protocol in ("vless", "vmess") else {"clients": [{"password": "fixture-password"}]}
            if protocol == "vless":
                server_settings["decryption"] = "none"
            settings = {"vnext": [{"address": "10.0.2.2", "port": port, "users": users}]}
            if protocol == "trojan":
                settings = {"servers": [{"address": "10.0.2.2", "port": port, "password": "fixture-password"}]}
            if flat:
                settings = {"address": "10.0.2.2", "port": port}
                if protocol in ("vless", "vmess"):
                    settings |= {"id": uuid, "encryption": "none"} if protocol == "vless" else {"id": uuid}
                elif protocol in ("socks", "http"):
                    settings |= {"user": "fixture-user", "pass": "fixture-password"}
                    server_settings = {"accounts": [{"user": "fixture-user", "pass": "fixture-password"}]}
                    if protocol == "socks":
                        server_settings["auth"] = "password"
                else:
                    settings["password"] = "fixture-password"
                    if protocol == "shadowsocks":
                        settings["method"] = "aes-128-gcm"
                        server_settings = {"method": "aes-128-gcm", "password": "fixture-password"}
            inbound.append({"tag": name, "listen": "127.0.0.1", "port": port, "protocol": protocol,
                            "settings": server_settings, "streamSettings": server_stream or stream})
            clients.append({"name": name, "expectSuccess": expect_success, "requiresTfo": requires_tfo, "expectImport": expect_import, "config": {"outbounds": [{"tag": name, "protocol": protocol,
                            "settings": settings, "streamSettings": stream}]}})
            return port

        def native_reference(name, uri, member, expect_success=True, **checks):
            path = f"/subscription/{name}"
            subscriptions[path] = uri
            clients.append({"name": name, "config": uri, "providerNode": member, "expectSuccess": expect_success,
                "nativeSubscription": f"http://10.0.2.2:{target.server_port}{path}", **checks})

        add("vless-tcp", "vless", {"network": "tcp", "security": "none"})
        encryption_keys = subprocess.check_output([args.xray, "vlessenc"], text=True)
        decryptions = re.findall(r'^"decryption": "([^"]+)"', encryption_keys, re.MULTILINE)
        encryptions = re.findall(r'^"encryption": "([^"]+)"', encryption_keys, re.MULTILINE)
        if len(decryptions) != 2 or len(encryptions) != 2:
            raise RuntimeError("Xray vlessenc must provide X25519 and ML-KEM-768 authentication pairs")
        for auth, private, public in zip(("x25519", "mlkem768"), decryptions, encryptions):
            for appearance in ("native", "xorpub", "random"):
                for rtt in ("0rtt", "1rtt"):
                    name = f"vless-encryption-{auth}-{appearance}-{rtt}"
                    listen = add(name, "vless", {"network": "tcp", "security": "none"})
                    inbound[-1]["settings"]["decryption"] = f"mlkem768x25519plus.{appearance}.600s.{private.rsplit('.', 1)[1]}"
                    encryption = f"mlkem768x25519plus.{appearance}.{rtt}.{public.rsplit('.', 1)[1]}"
                    original = clients[-1]["config"]
                    original["outbounds"][0]["settings"]["vnext"][0]["users"][0]["encryption"] = encryption
                    clients[-1]["sourceControl"] = copy.deepcopy(original)
                    uri = f"vless://{uuid}@10.0.2.2:{listen}?encryption={urllib.parse.quote(encryption, safe='')}&security=none&type=tcp#{name}"
                    clients[-1]["config"] = uri
                    clients.append({"name": name + "-json", "node": name, "config": original})
                    native_reference(name + "-native", uri, name)
        add("vless-ws", "vless", {"network": "ws", "wsSettings": {"path": "/fixture"}})
        add("vmess-ws", "vmess", {"network": "ws", "wsSettings": {"path": "/fixture"}})
        add("vless-grpc", "vless", {"network": "grpc", "grpcSettings": {"serviceName": "fixture"}})
        for protocol in ("vless", "vmess"):
            http_header = {"network": "tcp", "tcpSettings": {"header": {"type": "http", "request": {
                "path": ["/camouflage"], "headers": {"Host": ["fixture.invalid"]}
            }}}}
            name = f"{protocol}-http-camouflage-uri"
            port = add(name, protocol, http_header)
            clients[-1]["sourceControl"] = clients[-1]["config"]
            if protocol == "vless":
                clients[-1]["config"] = f"vless://{uuid}@10.0.2.2:{port}?type=tcp&headerType=http&path=%2Fcamouflage&host=fixture.invalid#{name}"
            else:
                share = {"v": "2", "ps": name, "add": "10.0.2.2", "port": port, "id": uuid,
                    "aid": "0", "scy": "auto", "net": "tcp", "type": "http", "path": "/camouflage", "host": "fixture.invalid"}
                clients[-1]["config"] = "vmess://" + base64.b64encode(json.dumps(share).encode()).decode()

        xhttp = {"network": "xhttp", "xhttpSettings": {"path": "/fixture", "mode": "stream-up"}}
        add("vless-xhttp", "vless", xhttp | client_tls, xhttp | server_tls)
        split = {"network": "xhttp", "xhttpSettings": {"path": "/fixture", "mode": "stream-up"}} | client_tls
        split_port = add("vless-xhttp-split", "vless", split, xhttp | server_tls)
        split["xhttpSettings"]["extra"] = {"downloadSettings": {"address": "10.0.2.2", "port": split_port,
            "network": "xhttp", "xhttpSettings": {"path": "/fixture"}} | client_tls}
        add("trojan-tls", "trojan", {"network": "tcp"} | client_tls, {"network": "tcp"} | server_tls)
        for network, options in [
            ("tcp", {}),
            ("ws", {"wsSettings": {"path": "/trojan-fixture"}}),
            ("grpc", {"grpcSettings": {"serviceName": "trojan-fixture"}}),
            ("httpupgrade", {"httpupgradeSettings": {"path": "/trojan-fixture", "host": "fixture.invalid"}}),
        ]:
            stream = {"network": network} | options
            add(f"trojan-plain-{network}", "trojan", stream | {"security": "none"},
                expect_success=False, expect_import=False)
            if network != "tcp":
                add(f"trojan-tls-{network}", "trojan", stream | client_tls, stream | server_tls)
        for name, pin, verify_name, success in [
            ("tls-leaf-pin", leaf_pin, None, True),
            ("tls-bad-pin", "00" * 32, None, False),
            ("tls-ca-name", ca_pin, "certificate.fixture.invalid", True),
            ("tls-ca-wrong-name", ca_pin, "wrong.fixture.invalid", False),
            ("tls-name-untrusted", None, "fixture.invalid", False),
        ]:
            settings = {"serverName": "fixture.invalid", "fingerprint": "chrome"}
            if pin:
                settings["pinnedPeerCertSha256"] = pin
            if verify_name:
                settings["verifyPeerCertByName"] = verify_name
            add(name, "vless", {"network": "tcp", "security": "tls", "tlsSettings": settings},
                {"network": "tcp"} | server_tls, expect_success=success)
        for protocol in ("vless", "vmess", "socks", "http", "shadowsocks"):
            add(f"{protocol}-flat", protocol, {"network": "tcp"}, flat=True)
        add("trojan-flat", "trojan", {"network": "tcp"} | client_tls, {"network": "tcp"} | server_tls, flat=True)
        add("vless-httpupgrade", "vless", {"network": "httpupgrade", "httpupgradeSettings": {"path": "/fixture", "host": "fixture.invalid"}})

        generated = subprocess.check_output([args.xray, "x25519"], text=True)
        private = re.search(r"Private\s*Key:\s*(\S+)", generated, re.IGNORECASE).group(1)
        public = re.search(r"(?:Public\s*Key|Password(?: \(PublicKey\))?):\s*(\S+)", generated, re.IGNORECASE).group(1)
        reality = {"network": "tcp", "security": "reality"}
        plain_port = add("vless-reality", "vless", reality | {"realitySettings": {"serverName": "fixture.invalid",
            "fingerprint": "chrome", "publicKey": public, "shortId": "aabbccdd"}},
            reality | {"realitySettings": {"dest": f"127.0.0.1:{fallback.server_port}", "xver": 0,
            "serverNames": ["fixture.invalid"], "privateKey": private, "shortIds": ["aabbccdd"]}})
        plain_client = clients[-1]["config"]
        def reality_uri(port):
            return f"vless://{uuid}@10.0.2.2:{port}?security=reality&sni=fixture.invalid&pbk={public}&sid=aabbccdd"

        clients.append({"name": "vless-reality-uri", "config": reality_uri(plain_port) + "#vless-reality-uri"})
        native_base = reality_uri(plain_port) + "&support-x25519mlkem768=true"
        native_reference("native-reality-control", native_base + "#vless-reality-uri", "vless-reality-uri")
        pqv_uri = native_base + "&pqv=fixture-required-verification#vless-reality-pqv"
        clients.append({"name": "vless-reality-pqv", "config": pqv_uri, "expectImport": False,
                        "expectSuccess": False, "expectedIssue": "UNSUPPORTED_FIELD"})
        if not args.require_reality_mldsa65:
            # The old pin ignores pqv. Never select this expectation from a failed handshake.
            native_reference("native-discards-pqv", pqv_uri, "vless-reality-pqv")
        else:
            seed, verify = mldsa65_pair(args.xray)
            _, wrong = mldsa65_pair(args.xray)
            if verify == wrong:
                raise RuntimeError("Xray generated identical ML-DSA-65 verification keys")
            signed = copy.deepcopy(inbound[-1])
            signed_port = free_port()
            signed.update(tag="signed-reality", port=signed_port)
            signed["streamSettings"]["realitySettings"]["mldsa65Seed"] = seed
            inbound.append(signed)
            ports.append(signed_port)
            for case, port, pqv, success in [
                ("valid", signed_port, verify, True),
                ("wrong-key", signed_port, wrong, False),
                ("unsigned", plain_port, verify, False),
            ]:
                member = "reality-" + case
                uri = f"{reality_uri(port)}&pqv={pqv}"
                native_reference("native-" + member, f"{uri}&support-x25519mlkem768=true#{member}", member, success)
                config = copy.deepcopy(plain_client)
                outbound = config["outbounds"][0]
                outbound["tag"] = member + "-json"
                outbound["settings"]["vnext"][0]["port"] = port
                outbound["streamSettings"]["realitySettings"]["mldsa65Verify"] = pqv
                if success:
                    # Confirm the signed peer works from Xray itself before starting Android.
                    clients[-1]["sourceControl"] = config
                if args.check_converted_mldsa65:
                    clients.append({"name": member + "-uri", "config": f"{uri}#{member}-uri", "expectSuccess": success})
                    clients.append({"name": outbound["tag"], "config": config, "expectSuccess": success})

            if args.check_mixed_reality:
                valid = f"{reality_uri(signed_port)}&pqv={verify}#signed-entry"
                other = reality_uri(plain_port) + "#plain-entry"
                mixed = "\n".join((valid, pqv_uri, other))
                encoded = base64.b64encode(mixed.encode()).decode()
                members = ["signed-entry", "plain-entry"]
                native_reference("native-reality-mixed", mixed, members[0], expectedMembers=members, expectedNow=members[0])
                native_reference("native-reality-pinned", encoded, members[0], False, expectedMembers=members,
                                 defaultSelected="vless-reality-pqv", expectedNow="REJECT",
                                 destination=f"http://10.0.2.2:{target.server_port}")
                # A direct connection from the emulator would reach this host listener.
                native_reference("native-reality-empty", pqv_uri, "REJECT", False, expectedMembers=["REJECT"],
                                 expectedNow="REJECT", destination=f"http://10.0.2.2:{target.server_port}")
                for suffix, source in [("uri", mixed), ("base64", encoded)]:
                    clients.append({"name": "reality-mixed-" + suffix, "config": source, "node": members[0],
                                    "partialIssue": "UNSUPPORTED_FIELD"})

                def reality_node(name, port, key=None):
                    node = copy.deepcopy(plain_client["outbounds"][0])
                    node["tag"] = name
                    node["settings"]["vnext"][0]["port"] = port
                    if key:
                        node["streamSettings"]["realitySettings"]["mldsa65Verify"] = key
                    return node

                nodes = [reality_node(members[0], signed_port, verify),
                         reality_node("bad-entry", plain_port, "fixture-required-verification"),
                         reality_node(members[1], plain_port)]
                clients.append({"name": "reality-mixed-json", "config": {"outbounds": nodes},
                                "node": members[0], "partialIssue": "INVALID_NODE"})

        add("socket-mptcp", "vless", {"network": "tcp", "sockopt": {"tcpMptcp": True}}, {"network": "tcp"})
        add("socket-tfo", "vless", {"network": "tcp", "sockopt": {"tcpFastOpen": True}}, {"network": "tcp"}, requires_tfo=True)

        config = temp / "server.json"
        # New Xray blocks private targets by default; allow only this fixture's HTTP endpoint.
        direct = {"protocol": "freedom", "tag": "direct", "settings": {"finalRules": [
            {"action": "allow", "network": "tcp", "ip": ["127.0.0.1/32"], "port": target.server_port}
        ]}}
        # Positive controls prove rejected plaintext configs work in their source core.
        controls, control_outbounds, control_rules = {}, [], []
        for client in clients:
            if client.get("expectImport", True) and "sourceControl" not in client:
                continue
            if isinstance(client["config"], str) and "sourceControl" not in client:
                continue
            name = "source-" + client["name"]
            port = free_port()
            ports.append(port)
            controls[name] = port
            outbound = json.loads(json.dumps(client.get("sourceControl", client["config"])["outbounds"][0]))
            outbound["tag"] = name
            for endpoint in outbound["settings"].get("servers", outbound["settings"].get("vnext", [])):
                endpoint["address"] = "127.0.0.1"
            control_outbounds.append(outbound)
            inbound.append({"tag": name, "listen": "127.0.0.1", "port": port, "protocol": "http"})
            control_rules.append({"type": "field", "inboundTag": [name], "outboundTag": name})
        config.write_text(json.dumps({"log": {"loglevel": "info"}, "inbounds": inbound,
            "outbounds": [direct] + control_outbounds, "routing": {"rules": control_rules}}))
        fixture = temp / "clients.json"
        fixture.write_text(json.dumps({"destination": f"http://127.0.0.1:{target.server_port}", "clients": clients}))
        fixture.chmod(0o600)
        log = cleanup.enter_context((temp / "xray.log").open("w+"))
        process = subprocess.Popen([args.xray, "run", "-config", str(config)], stdout=log, stderr=subprocess.STDOUT)

        def stop_xray():
            process.terminate()
            try:
                process.wait(timeout=5)
            except subprocess.TimeoutExpired:
                process.kill()
                process.wait()
        cleanup.callback(stop_xray)
        deadline = time.monotonic() + 10
        for port in ports:
            while True:
                if process.poll() is not None:
                    raise RuntimeError("Local Xray server failed to start; check protocol support in this Xray build")
                try:
                    with socket.create_connection(("127.0.0.1", port), timeout=.2):
                        break
                except OSError:
                    if time.monotonic() > deadline:
                        raise RuntimeError("Local Xray listener did not start")
                    time.sleep(.1)

        for name, port in controls.items():
            connection = http.client.HTTPConnection("127.0.0.1", port, timeout=10)
            try:
                connection.request("GET", f"http://127.0.0.1:{target.server_port}/{name}")
                response = connection.getresponse()
                if response.status != 204 or name not in observed:
                    log.flush()
                    log.seek(0)
                    raise RuntimeError(f"Source Xray positive control failed: {name}, HTTP {response.status}\n{log.read()[-6000:]}")
                response.read()
            finally:
                connection.close()
        observed.difference_update(controls)

        remote = "/data/local/tmp/mihomet-xray-clients.json"
        cleanup.callback(lambda: subprocess.run(adb + ["shell", f"rm -f {shlex.quote(remote)}"], capture_output=True))
        cleanup.callback(lambda: subprocess.run(adb + ["shell", f"run-as {package} rm -f cache/xray-loopback.json"], capture_output=True))
        subprocess.run(adb + ["push", str(fixture), remote], check=True, capture_output=True)
        shell(f"run-as {package} cp {shlex.quote(remote)} cache/xray-loopback.json")
        result = shell("am instrument -w -e class org.mihomet.app.XrayLoopbackInstrumentedTest "
                       "-e xrayLoopbackFixture xray-loopback.json "
                       f"{package}.test/androidx.test.runner.AndroidJUnitRunner", capture_output=True, text=True)
        print(result.stdout)
        expected = {client["name"] for client in clients if client.get("expectSuccess", True)}
        unavailable = re.findall(r"TFO_UNAVAILABLE: (\S+)", result.stdout)
        if unavailable not in ([], ["socket-tfo"]):
            raise RuntimeError("Unexpected TCP Fast Open exemption")
        expected.difference_update(unavailable)
        if result.stdout.count("OK (1 test)") != 1 or observed != expected or fetched != subscriptions.keys():
            log.flush()
            log.seek(0)
            print("Local fixture server diagnostics:\n" + log.read()[-6000:])
            raise RuntimeError(f"Loopback verification failed; missing requests: {sorted(expected - observed)}; unexpected requests: {sorted(observed - expected)}; unfetched providers: {sorted(subscriptions.keys() - fetched)}")
        print(f"Fetched {len(fetched)} providers. REALITY accepted {sorted(n for n in observed if 'reality' in n)}. "
              f"Rejected {sorted(c['name'] for c in clients if 'reality' in c['name'] and c['name'] not in observed)}.")
        print(f"Verified {len(expected)} successful requests and {len(clients) - len(expected)} rejected cases against local Xray, plus {len(controls)} source-core positive controls; no public proxies contacted.")


if __name__ == "__main__":
    main()
