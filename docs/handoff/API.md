# Host contract

Implemented in `windows/host/Host.cpp`, `HostRoutes.cpp`, `HostSessionRoutes.cpp` and `DirectNetwork.cpp`. The source wins if this file disagrees.

## LAN server: `http://<pc-ip>:7575`

Every non-GET request needs `Origin: http://<same host:port>`. The Host header must be an IP address, `localhost` or this PC's name. The private-address restriction is always enabled. Non-private source addresses get 403.

| Request | Result |
|---|---|
| `GET /api/hello` (no sign-in) | `{service:"lanremote", name, version, platform:"windows", deviceType, passwordRequired, passwordSet, authenticated, deviceTrust}`, plus `lan:[{mac,ip,broadcast,subnet}]` when authenticated |
| `POST /api/auth` `{password}` | 200 `{ok:true}` and cookie `tr_direct` (HttpOnly, SameSite=Strict, session only, 12-hour server lifetime) |
| `POST /api/trust` | Send `{action:"challenge",key,pair}` for a single-use 30-second nonce. Send `{action:"prove",key,pair,nonce,signature,name}` for pending approval or a login cookie. |
| `POST /api/logout` | Clears the cookie and ends this device's sessions |
| `GET /api/sessions/{id}/text-focus` | Returns `{editable:boolean}` for a viewer's session after a tap. View-only access returns 403. No field contents are returned. |
| Any other `/api/*` | Needs the cookie, unless a password is not required |

Errors:

- 400 `authRequired`: empty password
- 401 `{error:"Incorrect password.", authRequired:true}`, or `"Authentication required."`
- 429 `authRequired`: 5 wrong attempts per minute per IP, or 40 in total
- 403 `code:"password-not-set"`: the owner has not chosen a password
- 403 `code`: `clipboard-disabled`, `files-disabled`, `view-only`

`GET /api/status` for a viewer includes `name, version, url, codecs, displays, sessions` (own only), `update:{current, state:"idle"}`, `direct:{enabled,port}`, `permissions:{input,clipboard,files}` and `lan`.

The data channel sends `{"type":"permissions-changed"}` to refresh viewer permissions. Data-channel message `{"type":"host-disconnected"}` is sent just before the owner disconnects a device.

Removed: `/api/peers`, `/api/update/*`, `?token=`, `{token}` sign-in, `409 reverse-control`, `wakeablePeers`. `/api/wake` takes only `{mac, broadcast?}`.

## Local control API: `http://127.0.0.1:17591`

For the desktop window, tray and command line. Non-GET requests need `Origin: http://127.0.0.1:17591`.

- `GET /api/status`: as above, plus `launchAtLogin, remoteUnlock, virtualDisplayDriverInstalled, firewallOpen`, `sessions[].owner` and `.connectedSeconds`, and full `direct`: `{enabled, port, requirePassword, passwordSet, lanOnly, discoverable, allowInput, allowClipboard, allowFiles, addresses:[{interface,address,label,url}], urls, error?}`
- `POST /api/trust/manage` takes `{action,id?}`. Use grantMesh or blockMesh with a trusted device id to change remote access. Mesh login uses the mesh signature purpose. Remote pairing uses mesh-pair, a dedicated beginMesh window and approveMesh with the full device fingerprint. Mesh challenges are bound to the requesting IP. The direct configuration includes meshEnabled, meshInput, meshAudio, meshClipboard and meshFiles, all false by default. Use `begin` or `cancel` for the two-minute window. Use `approve` or `revoke` with the full fingerprint. Status exposes `direct.trust` with `devices`, optional `seconds` and optional `pending`. Device records contain `name` and `id`. The limit is 32 approvals.
- Pairing uses `pair:true`. Sign UTF-8 `LanRemote-v1|pair|<nonce>|<key>` with ECDSA P-256 and SHA-256. For login use `pair:false` and replace `pair` in the message with `login`. Encode the public key (x then y) and signature (r then s) as lowercase hex, each component 32 bytes. The id is SHA-256 of the UTF-8 key string in lowercase hex. Compare the first 12 hex digits.
- `POST /api/direct`: writable settings (excluding the read-only `lanOnly` and status fields), plus `password`, `clearPassword`, `signOutAll`. Returns the `direct` object or `{error}`
- `POST /api/settings` `{launchAtLogin}`
- `POST /api/kick` `{id}` or `{all:true}`
- `POST /api/displays` `{width,height}` (412 `vdd-not-installed`), `DELETE /api/displays/virtual`

## Discovery

Send UDP `LANREMOTE_DISCOVER 1` to port 47575. Each PC replies with `{service:"lanremote", name, port, version, platform, deviceType, passwordRequired}`. No reply when remote access or `discoverable` is off.
