# LanRemote desktop preview

This preview adds hosting and viewing on Linux x64 and macOS (Apple Silicon and Intel). The stable Windows and Android releases stay on their existing versions. The preview is built from `desktop/` and the shared browser viewer in `web/`. The older `macos/` and `linux/` implementations are separate upstream code.

## Install

Sign in to the private repository and open a successful [Desktop preview build](https://github.com/rupom365/LanRemote/actions/workflows/desktop.yml). Download the artifact for your operating system and architecture, extract the ZIP, and check the package name.

| System | Package | Host requirements |
| --- | --- | --- |
| Apple Silicon or Intel Mac | arm64 or x64 DMG | Screen recording permission, Accessibility for control, system audio permission for sound |
| Ubuntu or Debian x64 | DEB | X11 or a desktop with a working screen sharing portal |
| Fedora x64 | RPM | Same as above |
| Other Linux x64 | AppImage | Compatible runtime and desktop integration |

The Mac preview has no Developer ID signature or notarization. If your device blocks the app, use a local development build or wait for signed packages. Keep operating system protections enabled.

Linux input needs Python 3.9 or later at `/usr/bin/python3`. X11 uses libX11 and libXtst. Wayland needs Python GI, libxkbcommon, PipeWire, and the desktop's ScreenCast and RemoteDesktop portals. System audio needs `parec` and a PulseAudio or PipeWire-Pulse server. On Ubuntu the optional helper dependencies are available via `sudo apt install python3-gi libxkbcommon0 libxtst6 pulseaudio-utils`. On Fedora use `sudo dnf install python3-gobject libxkbcommon libXtst pulseaudio-utils`.

## Connect

1. On the host select **Share this desktop**, a private IPv4 address and a display. Choose a unique LAN password of 12 or more characters. Leave mouse, keyboard and audio off unless you need them. The password is valid until sharing stops.
2. Select **Start sharing**. Approve the operating system prompts. On Wayland select the screen in the system picker. If control is enabled, a second prompt asks for keyboard and pointer access to the whole desktop. If denied, retry with control off.
3. On the viewer choose **Connect to a computer** and enter the displayed address, including port 7575. You can also open that URL in a browser or use **Add by IP** in the Android app. The preview has no automatic host discovery.
4. For key-based sign-in, select **Pair device** on the host, then **Pair with PC** on the viewer. Compare all three groups of the code before approving on the host. Select **Connect after approval** on the viewer. The host must approve within two minutes. Sign out first if a viewer is already connected.
5. Choose **Stop sharing** to disconnect, close the listener and clear sessions. Trusted public keys remain until revoked. Revoking a device stops sharing.

For Mesh, connect both devices to your existing Cloudflare One team. Choose the host's actual Mesh address in the 100.96.0.0/12 range. Confirm the selected adapter belongs to Cloudflare. The Mac interface name alone cannot identify a VPN provider. Use a dedicated device policy. A new Mesh client must pair even if it was trusted on LAN. Password login is blocked on Mesh.

## Preview boundaries

- One selected address, one screen, and one viewer at a time. Hosting requires an open desktop app. Capture is limited to 30 fps. Stop and restart sharing to change permissions.
- Login and signaling use plain HTTP. Use trusted private networks only. Do not expose the service publicly. WebRTC needs a direct media path. There is no relay.
- Wayland control uses relative motion. Use trackpad mode and verify pointer position before clicking. Compositor support varies. X11 text entry depends on the active keyboard layout.
- Computer audio uses the default output on Linux. Mac audio depends on operating system support and consent. Turn off audio if unavailable.
- No clipboard synchronization, file transfer, Wake-on-LAN, virtual displays, unattended startup, or live quality changes on these preview hosts.
- CI checks both Mac binary architectures and disk images. Linux exercises X11 sharing in Xvfb. A physical Mac, Wayland desktops and connections across an actual Mesh still need device testing.

## Development

Use Node 24. In `desktop/`, run `npm ci` and `npm test`. On macOS compile the helper with `swiftc -O helpers/input.swift -o helpers/mac-input`. Use `npm start` to open the app. The [desktop workflow](../.github/workflows/desktop.yml) contains the package and smoke test commands. Its Linux integration test runs on a disposable display with a temporary random password.
