# LanRemote native desktop

LanRemote supports hosting on Linux x64 and macOS 13+ (Apple Silicon and Intel). Open **Connect to a computer** to launch the shared viewer in your default browser. The app does not bundle Chromium or Node.js.

The C++ host reuses the project's TailRTC transport, HTTP server and Opus encoder. macOS uses Swift, AppKit, ScreenCaptureKit and VideoToolbox. Linux uses GTK 3 through Python GI, with GStreamer for video and computer audio. The earlier upstream desktop apps are separate from this release.

## Install

Download the matching file from the [3.1.0 release](https://github.com/rupom365/LanRemote/releases/tag/v3.1.0) and compare its SHA-256 digest with the accompanying manifest.

| System | Package | How to install |
| --- | --- | --- |
| Apple Silicon | arm64 DMG | Open the disk image and drag LanRemote into Applications |
| Intel Mac | x64 DMG | Use the Intel disk image |
| Ubuntu or Debian x64 | DEB | Run `sudo apt install ./LanRemote-3.1.0-linux-amd64.deb` |
| Fedora x64 | RPM | Run `sudo dnf install ./LanRemote-3.1.0-linux-x86_64.rpm` |
| Other compatible Linux x64 | AppImage | Allow execution and open it from your desktop |

**Upgrading from beta 1** — quit the previous host first. Use the matching installer or replace the old app. Native hosts keep separate trust stores, so pair devices again. Browser sign-in uses your browser profile. Existing stable Windows approvals are unaffected.

Mac packages are ad hoc signed for local integrity checks. They have no Developer ID signature or Apple notarization. If your device blocks the app, use a local development build or wait for signed packages. Allow screen recording for capture and Accessibility for keyboard and mouse control. Computer audio may require a separate system permission.

Linux packages rely on system libraries. The download size excludes dependencies installed by the package manager. The AppImage also needs compatible system libraries. Use DEB or RPM where available. The Linux build targets Ubuntu 24.04 and requires a compatible glibc, OpenSSL 3 and C++ runtime. It needs Python 3.9+ at `/usr/bin/python3`, PyGObject, GTK 3, GStreamer GI bindings, base and good plug-ins, and the x264 encoder or OpenH264 with h264parse. X11 uses ximagesrc and libXtst. Wayland needs libxkbcommon, the GStreamer PipeWire plug-in and the desktop's ScreenCast and RemoteDesktop portals. Computer audio uses the default PulseAudio or PipeWire-Pulse output monitor.

## Connect

1. On the host select **Share this desktop** (or **Share this Mac**) and a display. Tick **Local network**, **Cloudflare Mesh** or both, each with its address. Local network is ticked by default. Choose a unique password of 12 or more characters, which the local network needs. Leave mouse, keyboard and audio off unless you need them. The password is valid until sharing stops.
2. Select **Start sharing**. Approve the operating system prompts. On Wayland select the screen in the system picker. If control is enabled, a second prompt asks for keyboard and pointer access to the whole desktop. If denied, retry with control off.
3. On the viewer choose **Connect to a computer** and enter the displayed address, including port 7575. You can also open that URL in a browser or use **Add by IP** in the Android app. The native host has no automatic host discovery.
4. For key-based sign-in, select **Pair device** on the host, then **Pair with PC** on the viewer. Compare all three groups of the code before approving on the host. Select **Connect after approval** on the viewer. The host must approve within two minutes. Sign out first if a viewer is already connected.
5. Choose **Stop sharing** to disconnect, close the listener and clear sessions. Trusted public keys remain until revoked. Revoking a device stops sharing.

For Mesh, connect both devices to your existing Cloudflare One team. Choose the host's actual Mesh address in the 100.96.0.0/12 range. Confirm the selected adapter belongs to Cloudflare. The Mac interface name alone cannot identify a VPN provider. Use a dedicated device policy. Mesh accepts only paired devices unless you tick **Allow password sign-in on Mesh**, which needs a password of at least 12 characters. Either route can be switched off or on while sharing. A route that is off closes its port at once and ends its sessions. If one route's address changes, only that route stops. LAN and Mesh key approvals remain separate.

## Platform limits

- One address per route, one screen, and one viewer at a time. Hosting requires an open desktop app. Capture is limited to 30 fps. Stop and restart sharing to change permissions.
- Login and signaling default to HTTP. Choose HTTPS before starting sharing and follow [certificate installation](../README.md#https-on-lan-and-mesh). Use trusted private networks only. Do not expose the service publicly. WebRTC needs a direct media path. There is no relay.
- Wayland control uses relative motion. Use trackpad mode and verify pointer position before clicking. Compositor support varies. X11 text entry depends on the active keyboard layout.
- Computer audio uses the default output on Linux. Mac audio depends on operating system support and consent. Turn off audio if unavailable.
- No clipboard synchronization, file transfer, Wake-on-LAN, virtual displays, unattended startup, or live quality changes on Mac and Linux hosts.
- CI checks both Mac binary architectures and disk images. Linux exercises X11 sharing in Xvfb. A physical Mac, Wayland desktops and connections across an actual Mesh still need device testing.

## Development

From `desktop/`, run `bash build.sh` to build the shared library and test browser signature compatibility. The first build downloads checksum-verified Mbed TLS sources. On a Mac run `bash mac.sh "$(uname -m)"` to create the app and disk image. On Ubuntu use `bash linux.sh` to assemble DEB, RPM and AppImage. See the [native workflow](../.github/workflows/desktop.yml) for packaging tools and test commands. It checks the 10 MB download limit per file, Mac binary architectures and disk images, and Linux browser streaming on a disposable X11 display. The browser automation dependencies are used only for testing.
