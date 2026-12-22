"""Native TLS smoke test. No capture, audio, input or saved credentials."""
import ctypes
import hashlib
import http.client
import json
import os
from pathlib import Path
import secrets
import socket
import ssl
import tempfile
import time

lib = ctypes.CDLL("build/liblanremote.so")
lib.lr_addresses.restype = lib.lr_state.restype = ctypes.c_char_p
ip = next(item["ip"] for item in json.loads(lib.lr_addresses()) if not item["mesh"])
password = secrets.token_hex(24)
with tempfile.TemporaryDirectory() as directory:
    keys = os.fsencode(Path(directory) / "test")
    previous = None
    for mode in (1, 1, 2):
        assert lib.lr_start(os.fsencode(directory), ip.encode(), b"", password.encode(), keys, 1280, 720, 0, 0, mode, 0, 0)
        try:
            state = json.loads(lib.lr_state(keys))
            assert state["url"] == f"https://{ip}:7575"
            ca = (Path(directory) / "test-public" / f"LanRemote-{ip}.crt").read_bytes()
            assert hashlib.sha256(ca).hexdigest() == state["fingerprint"]
            if previous is not None:
                assert (previous == ca) == (mode == 1)
            previous = ca
            browser = http.client.HTTPConnection(ip, 7575, timeout=4)
            browser.request("GET", "/")
            redirect = browser.getresponse()
            assert redirect.status == 307 and redirect.getheader("Location") == state["url"] + "/"
            browser.close()
            context = ssl.create_default_context(cadata=ssl.DER_cert_to_PEM_cert(ca))
            conn = http.client.HTTPSConnection(ip, 7575, context=context, timeout=4)
            conn.request("POST", "/api/auth", json.dumps({"password":password}),
                         {"Origin":state["url"], "Content-Type":"application/json"})
            response = conn.getresponse()
            assert response.status == 200, response.read()
            assert "; Secure" in response.getheader("Set-Cookie")
            conn.close()
        finally:
            lib.lr_stop()
    print("Native HTTPS login, identity persistence and rotation passed")

    # Each route has its own rules, and switching one off closes its port and ends its sign-ins.
    web = os.fsencode(directory)
    assert not lib.lr_start(web, ip.encode(), b"", b"short", keys, 1280, 720, 0, 0, 0, 0, 0)
    assert not lib.lr_start(web, b"", ip.encode(), b"", keys, 1280, 720, 0, 0, 0, 0, 0)
    assert not lib.lr_start(web, b"", b"", password.encode(), keys, 1280, 720, 0, 0, 0, 0, 0)
    assert lib.lr_start(web, ip.encode(), b"", password.encode(), keys, 1280, 720, 0, 0, 0, 0, 0)
    try:
        url = f"http://{ip}:7575"
        conn = http.client.HTTPConnection(ip, 7575, timeout=4)
        conn.request("POST", "/api/auth", json.dumps({"password":password}),
                     {"Origin":url, "Content-Type":"application/json"})
        response = conn.getresponse()
        response.read()
        assert response.status == 200
        cookie = response.getheader("Set-Cookie").split(";")[0]
        conn.close()
        assert not lib.lr_route(2, ip.encode(), 0), "a local address must not serve Mesh"
        idle = socket.create_connection((ip, 7575), timeout=4)
        time.sleep(0.5)
        began = time.monotonic()
        assert lib.lr_route(1, b"", 0)
        assert time.monotonic() - began < 5, "closing a route must not wait for idle connections"
        try:
            assert idle.recv(1) == b"", "a closed route must end its open connections"
        except ConnectionResetError:
            pass
        idle.close()
        state = json.loads(lib.lr_state(keys))
        assert state["running"] and state["routes"] == [] and "url" not in state
        try:
            socket.create_connection((ip, 7575), timeout=2).close()
            raise AssertionError("a closed route still accepts connections")
        except ConnectionRefusedError:
            pass
        assert lib.lr_route(1, ip.encode(), 0)
        assert json.loads(lib.lr_state(keys))["url"] == url
        conn = http.client.HTTPConnection(ip, 7575, timeout=4)
        conn.request("GET", "/api/status", headers={"Cookie":cookie})
        assert conn.getresponse().status == 401, "a sign-in must end with its route"
        conn.close()
    finally:
        lib.lr_stop()
    assert not lib.lr_route(1, ip.encode(), 0), "routes only open while sharing"
print("Native route switching passed")
