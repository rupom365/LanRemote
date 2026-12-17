# Windows HTTP/1.1 contract baseline

This suite drives the real `tv::serve(test=true)` host and production routes through
Python's TCP sockets. Neither the Python suite nor the C++ launcher imports an HTTP
library. Each test owns a fresh process, OS-assigned loopback port, web fixtures,
transfer directory, in-memory Direct settings, and auth-rate-limit state. Direct fixture listeners
are also bound to loopback. Occupied-port reservations use Windows
`SO_EXCLUSIVEADDRUSE` to forbid wildcard/specific-address sharing. The
launcher stops cooperatively over stdin. Only its own process may be killed on a
shutdown timeout. The installed LanRemote service is never controlled.

From the repository root, in PowerShell:

```powershell
cmake -S windows -B "$env:LOCALAPPDATA\LanRemoteBuild\work\build-x64" -A x64 -DLANREMOTE_HTTP_TESTS=ON
cmake --build "$env:LOCALAPPDATA\LanRemoteBuild\work\build-x64" --config Release --target LanRemote lanremote-http-test -j 4
python tests/windows/test_http_contract.py
```

An alternate launcher is supported with `--host C:\absolute\path\lanremote-http-test.exe`.
The tests require Python 3 and the existing Windows build dependencies; no pip
packages, browser, clipboard changes, capture sessions, or production port are used.

## Coverage

The unittest cases cover fragmented and lowercase headers; sequential Keep-Alive
including HEAD stream alignment; Expect/Continue; small, empty, large fixed-length
and chunked uploads with exact byte verification; invalid chunks; FIN, RST, and
chunked premature EOF cleanup after observing real partial writes; large UTF-8
filename downloads; missing tokens; stalled downloads, independent connection
progress and file release; static MIME types, HEAD lengths and traversal; Host,
Origin, forwarding and Funnel checks; password login, cookies, permissions, logout, rotation,
file auth, rate limiting, configuration hot swap, rollback and disable; API size
boundaries and malformed JSON/framing; coalesced requests; and 20 concurrent mixed
requests. Upload collision and filename sanitization behavior is also checked.

The suite requires immediate final responses for rejected Expect requests and
connection closure after ambiguous framing or rejection with an unread body.
Unpadded fixed-length and chunked pipelines verify that prefetched bytes survive
request boundaries. The fixture uses a loopback Direct listener. It cannot exercise real LAN routing or firewall policy.

## Fixture hooks

`HostTestOptions` is ignored outside test mode. It overrides the local port and
web directory, reports the bound ephemeral port, isolates Transfer, and permits
in-memory `/api/direct` changes (normal test mode still forbids them). Transfer's
optional fixture directory bypasses Known Folders and stale production clipboard
file cleanup, and seeds the `known` token for a file named `文件 café.png` within
that directory. Normal construction preserves the existing behavior.

## Optional viewer test

Install Chrome and Node 24. This separate test captures a real screen on the test PC and plays it in a fresh headless browser on loopback. The fixture briefly enables input to test the focus permission and sends no remote clicks or keystrokes. No captured frames are saved. Run after building the HTTP fixture.

```powershell
npm install --prefix .build --ignore-scripts playwright-core
$env:NODE_PATH = "$pwd\.build\node_modules"
node tests/windows/viewer-smoke.cjs "$env:LOCALAPPDATA\LanRemoteBuild\work\build-x64\Release\lanremote-http-test.exe" web
```

Replace the final web directory with the extracted ZIP's Web folder to test packaged assets.

To test audio, set `$env:LANREMOTE_TEST_AUDIO='1'` before running the Node command. This plays a quiet one-second tone over the PC's default media output, checks for advancing WebRTC samples, audio energy and playback time, and tests mute and unmute. It saves no recordings.

For browser pairing run the following with the same NODE_PATH. The Mesh browser test intercepts the test origin in Chrome and verifies the signature purposes without communicating with Cloudflare. The native test_mesh covers the corresponding approval, challenge, peer and revocation checks.

    node tests/windows/mesh-browser-smoke.cjs web
