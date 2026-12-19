"""Native TLS smoke test. No capture, audio, input or saved credentials."""
import ctypes
import hashlib
import http.client
import json
import os
from pathlib import Path
import secrets
import ssl
import tempfile

lib = ctypes.CDLL("build/liblanremote.so")
lib.lr_addresses.restype = lib.lr_state.restype = ctypes.c_char_p
ip = next(item["ip"] for item in json.loads(lib.lr_addresses()) if not item["mesh"])
password = secrets.token_hex(24)
with tempfile.TemporaryDirectory() as directory:
    keys = os.fsencode(Path(directory) / "test")
    previous = None
    for mode in (1, 1, 2):
        assert lib.lr_start(os.fsencode(directory), ip.encode(), password.encode(), keys, 1280, 720, 0, 0, mode)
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
