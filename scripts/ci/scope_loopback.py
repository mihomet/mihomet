"""Verify actual rule selection on new connections before and after reload."""
import http.client
import http.server
import json
import pathlib
import secrets
import socket
import subprocess
import tempfile
import threading
import time

hits = []


class Target(http.server.BaseHTTPRequestHandler):
    def do_GET(self):
        hits.append(self.path)
        self.send_response(204)
        self.end_headers()


with tempfile.TemporaryDirectory() as work, http.server.ThreadingHTTPServer(("127.0.0.1", 0), Target) as server:
    threading.Thread(target=server.serve_forever, daemon=True).start()
    with socket.socket() as a, socket.socket() as b:
        for sock in (a, b):
            sock.bind(("127.0.0.1", 0))
        api, proxy = a.getsockname()[1], b.getsockname()[1]
    secret = secrets.token_hex(24)
    config = {
        "external-controller": f"127.0.0.1:{api}", "secret": secret, "port": proxy,
        "proxies": [{"name": n, "type": "direct"} for n in ("east", "west")],
        "proxy-groups": [{"name": "choice", "type": "select", "proxies": ["DIRECT", "east", "west"]}],
        "sub-rules": {"east": ["NETWORK,TCP,REJECT", "MATCH,east"], "west": ["NETWORK,TCP,DIRECT", "MATCH,west"]},
        "rules": ["XRAY-SCOPE,choice,REJECT", "MATCH,REJECT"],
    }
    path = pathlib.Path(work, "config.yaml")
    path.write_text(json.dumps(config))
    core = subprocess.Popen(["interop-mihomo/route-core", "-d", work])

    def put(endpoint, body):
        conn = http.client.HTTPConnection("127.0.0.1", api, timeout=3)
        try:
            conn.request("PUT", endpoint, json.dumps(body), {"Authorization": "Bearer " + secret, "Content-Type": "application/json"})
            res = conn.getresponse()
            assert res.status == 204, (res.status, res.read())
        finally:
            conn.close()

    try:
        for _ in range(100):
            try:
                socket.create_connection(("127.0.0.1", api), .1).close()
                break
            except OSError:
                time.sleep(.05)
        for turn, allowed in enumerate(("west", "east")):
            if turn:
                branches = config["sub-rules"]
                branches["east"][0], branches["west"][0] = branches["west"][0], branches["east"][0]
                path.write_text(json.dumps(config))
                put("/configs?force=true", {"path": str(path)})
            for name in ("east", "west", "DIRECT", "west", "east"):
                put("/proxies/choice", {"name": name})
                before = len(hits)
                conn = http.client.HTTPConnection("127.0.0.1", proxy, timeout=3)
                try:
                    conn.request("GET", f"http://127.0.0.1:{server.server_port}/{name}")
                    status = conn.getresponse().status
                except (http.client.RemoteDisconnected, ConnectionResetError):
                    status = None
                finally:
                    conn.close()
                assert (status == 204) == (name == allowed), (turn, name, status)
                assert hits[before:] == (["/" + name] if name == allowed else [])
    finally:
        core.terminate()
        core.wait(timeout=5)
        server.shutdown()
