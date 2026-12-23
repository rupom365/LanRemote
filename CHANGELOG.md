# Changelog

## v3.5.1 (2026-12-23)

- The phone's picture keeps its rounded corners in the Windows phone window. On some graphics hardware its square corners showed past the frame.
- A browser that does not trust the phone's certificate yet shows a clearer setup page: steps for Windows, Mac, Linux, Android and iPhone, chosen for the device in hand, copy buttons for the fingerprint commands, and the phone opens by itself once it is trusted.

## v3.5.0 (2026-12-22)

- Every host has separate switches for the local network and Cloudflare Mesh: Windows, Android, macOS and Linux. The local network is on by default. A route that is off is closed: nothing listens at its addresses, no discovery answers there, and its sessions end at once. Both off means nobody can connect.
- macOS and Linux can share on the local network and Mesh at the same time, and switch either while sharing.
- Tapping a text field on a controlled phone opens your keyboard, as it does for a PC.

## v3.4.0 (2026-12-22)

- Use your Android phone from a computer's browser. Set a password once and connect whenever you want, without pairing. Hosting stays on and returns after a restart.
- Direct control uses Android's debugging permissions instead of screen casting. There is no consent prompt or casting icon, it works on the lock screen, and the phone's display can be off while you use it. Casting with the touch control accessibility service remains for phones without it.
- New viewer that looks and behaves like the phone: sign in on its lock screen, use its power and volume buttons, open it in its own window, and reconnect by itself.
- Optional HTTPS for the phone with a certificate that works only for private addresses, and access away from home through Cloudflare Mesh.
- The mouse cursor shows what is under it on the phone and changes while dragging.
- LanRemote points out battery settings that would make the phone unreachable while its screen is off.
- The password is never sent over the network. Signing in also verifies the encryption keys of the video.
- The phone's screen goes straight into its H.264 encoder and out through TailRTC, the same low-delay transport the desktop hosts use. A phone that cannot encode fast enough drops old frames and lowers the picture size instead of falling behind.
- LanRemote for Windows has a **Devices** page. Add phones and computers and control them from the app. A phone opens as a phone on the desktop, with its screen and frame and no window around it.
- The phone's sound plays on the computer. Choose only there, on both, or only on the phone. Needs direct control and Android 12 or later.
- **Keep the phone awake** keeps the screen on while a computer is connected, and can be turned off.
- LanRemote for Android controls other Android phones the way it controls PCs. The other phone fills the screen, turns with it and gets the Back button.

## v3.3.0

- Leave LAN or Mesh ports blank to follow the default in Settings. Explicit ports remain fixed.
- Set a Wake IP to show a power button beside the saved PC menu. Use a learned or custom MAC address and an optional UDP port (default 9).
- Split IP addresses and ports into separate fields and added live encryption tags for LAN and Mesh.
- Automatically detect both protocol changes without a switch prompt. Block invalid certificates and keep saved passwords out of HTTP sign-in.
- Browser visits to the host root over HTTP redirect to the same IP and port when HTTPS is required. Login and API endpoints still require TLS.

## v3.2.0

- Added optional password access for new Mesh viewers. Permanent device trust still requires separate approval.
- Added independent HTTPS settings for LAN and Mesh, with public CA export, fingerprint verification and certificate replacement.
- Android supports HTTPS addresses in discovery, saved computers and alternate Mesh routes.

## v3.1.0 (2026-12-18)

- Windows, Android, macOS and Linux check GitHub for stable updates. Ignore pauses that version for seven days. Manual checks in About bypass the pause.
- Added verified package downloads, repository links and TailRemote credit to About.
- Install this release from GitHub to enable future update prompts.

## v3.0.0 (2026-12-17)

- Combined Windows, Android, macOS and Linux packages in one release with SHA-256 checksums.
- Native AppKit and GTK hosts support direct WebRTC sharing, optional input and computer audio, and separate LAN and Mesh device approvals. The desktop viewer opens in the default browser.
- Android keeps dev.rupom.lanremote and the 1.5.0 signing key. Windows keeps its x86 and x64 update paths.
- See [native host setup](docs/DESKTOP.md) for platform dependencies and feature limits.

## v2.5.1 (2026-12-17)

- Windows About shows the app version and build architecture, with a copy button for support.
- Includes all 2.5.0 changes and Android 1.5.0.

## v2.5.0 (2026-12-17)

- Windows x64 and x86 installers and portable packages, with update and repair screens.
- Pair a browser or Android directly through Cloudflare Mesh with approval on Windows.
- Vertical single-finger scrolling and adjustable touch scroll speed.
- Android 1.5.0 uses dev.rupom.lanremote and a new release signing key. Existing installations require separate pairing.
- GitHub Actions builds and tests both Windows architectures and signs four Android ABI variants plus a universal APK.

## v2.4.0 (2026-12-15)

- Paired release of LanRemote for Windows 2.4.0 and Android 1.4.0.
- Optional Cloudflare Mesh connections for locally paired Android devices, off by default. Windows controls access by device and can restrict input, sound, clipboard and file transfers.
- Local sign-in works independently of Cloudflare. Trusted devices sign a single-use challenge. The host can revoke individual approvals.
- Includes the refreshed Windows panel and Android interface, rotation lock, mobile keyboard support and PC audio.
- Mesh requires an enrolled Cloudflare One client on both ends. Live cross-network streaming has not yet been verified.

## Upstream TailRemote history

All notable changes to TailRemote are documented in this file.
Each release section is the single source of truth for GitHub Release notes (extracted via `python3 scripts/extract-changelog.py <version>`).

## v2.0.0 (2026-12-12)

### Highlights
- **Native Linux / Omarchy (Arch Linux & Hyprland) host**: Pure-C11 host packaged as a `~293 KB` Arch `.pkg.tar.zst` with a native Wayland control panel, hardware VA-API (AMD & Intel) and NVENC H.264/HEVC encoding, PipeWire Opus stereo audio, virtual displays, Wayland drag-and-drop and clipboard sync, automatic DPMS display wake and sleep inhibit, Wake-on-LAN (`/api/wake`), and automatic `ufw` `tailscale0` rule setup on package install.
- **Cross-platform file drag-and-drop & clipboard polish**: Seamless file drag-and-drop, file-manager drop targeting, and clipboard sync across macOS, Windows, and Linux.
- **Streaming, TailHTTP & visual polish**: Streaming and latency improvements, TailHTTP static file and bundled web asset optimizations, automatic system and browser language detection across all 9 locales, updated 3D app icons, and mobile touch viewer refinements (one-handed mouse dock hold-and-slide drag, responsive dock scaling, grouped arrow keys, **Maxxing** and **Data Saver** stream modes, and compact WebRTC stats in **Copy for AI** diagnostics).
- **Reliability & updates**: Windows GPU-less VM software capture and H.264 fallback, more reliable automatic Windows Firewall setup across all network profiles, independent per-platform update version tracking, and improved Hub window stability across platforms.

## v1.2.2 (2026-12-10)

### Fixes
- **macOS launch crash fix**: Fixed an Objective-C runtime crash (`SIGABRT`) that could occur when opening or resizing the TailRemote Hub window in `v1.2.1`. Windows binaries are unchanged from the signed `v1.2.1` release.

## v1.2.1 (2026-12-10)

### Highlights
- **Both installers back under 500 KB**: Trimmed binary and packaging overhead across both platforms and added a strict `< 500 KB` CI size gate on every release.
- **Windows hardware encoder sharpness & bitrate control**: Improved NVIDIA NVENC, Intel Quick Sync, and AMD AMF rate control and post-scroll text refinement across 1080p, 1440p, and 4K.
- **High-RTT weak-network recovery**: Improved TailRTC congestion recovery, NACK/RTX pacing, and static-frame refinement on 150-240 ms links.

### Fixes
- **macOS Spaces & Mission Control shortcuts (#14)**: Preserved native CoreGraphics arrow and function key classification flags so `Ctrl+Arrow` switches Spaces and triggers Mission Control reliably from remote browsers.
- **Windows hybrid-GPU Remote Unlock Lock Screen (#16)**: Hardened secure desktop capture with cross-adapter DXGI output fallback and a safe secure-desktop fallback path on hybrid-GPU laptops running in SYSTEM service mode.

## v1.2.0 (2026-12-10)

### Highlights
- **Razor-sharp 1440p60 / 4K60 text clarity & weak-network recovery**: Overhauled TailRTC pacing, congestion recovery, and post-scroll refinement across macOS and Windows. Cuts 1440p60 HEVC full p99 latency by 85% (17.2 ms vs. 113.0 ms), cuts 4K60 HEVC CPU usage by 50%, snaps dense text sharp within half a second of stopping, and keeps high-RTT / lossy links crisp and responsive.
- **Wake-on-LAN & Tailnet relay wake**: Wake sleeping machines on your LAN directly from the macOS/Windows panel, browser viewer, or `tailremote wake` CLI, automatically relaying magic packets through any online peer on the same network.
- **Self-contained Windows `TailOpus` (128 kbps) & `MiniQr`**: Replaced third-party `libopus` and `qrcodegen` with zero-dependency in-tree encoders for cleaner 128 kbps stereo audio and a leaner Windows host.
- **Folder drag-and-drop & instant clipboard transfer**: Drop full folders recursively with independent transfer jobs, live progress queue, and immediate remote clipboard upload.
- **Windows HDR-to-SDR tone-mapping**: Automatically captures Windows HDR desktops in FP16 and tone-maps to BT.709 SDR so colors stay accurate instead of washed out.
- **Chrome-first frameless Connect**: Clicking Connect on macOS or Windows now prioritizes Chrome (`--app` frameless window) for the best WebRTC hardware HEVC experience, falling back cleanly to Edge, Brave, or the system browser.

### Fixes
- **Non-US keyboards & dead keys**: Inject Windows Set-1 hardware scan codes and forward dead keys accurately across international layouts.
- **Windows reliability**: Skip background Tailscale peer discovery in LAN-only mode (#8), fix WGC `FrameArrivedHandler` COM marshaling (#10), accept Tailscale `/subproc` in non-elevated Serve checks (#11), and fix Win10 WGC stalls and cross-GPU readback.
- **Web & mobile viewer**: Click-to-expand top bar, 120s auto-reconnect across host reboots, iPad Safari pinch-zoom and Magic Keyboard cursor fixes, Android Chrome tab-switcher zoom preservation, English-only diagnostic telemetry, and hardened viewer state transitions.
- **macOS virtual displays & viewport scaling**: Retry virtual display activation cleanly and cap ScreenCaptureKit capture size to the viewer's physical display resolution.
- **Release integrity**: Added SLSA build-provenance attestations and pinned all release workflow actions to immutable commit SHAs.

## v1.1.0 (2026-12-08)

### Highlights
- **Both installers under 500 KB**: Offloaded DTLS/SRTP crypto to native OS libraries (`CommonCrypto`/`Security.framework` on macOS, Windows CNG on Windows), trimmed DTLS client code and unused dependencies, bringing both signed installers below 500 KB (macOS notarized `.dmg` 474 KB, Windows EV-signed `setup.exe` 484 KB, `TailRemote.exe` under 1 MB).
- **10-byte binary input protocol**: Replaced JSON on the high-frequency mouse, wheel, and keyboard DataChannel hot path with fixed-size binary frames (-92% payload size).
- **Streamlined zero-JSON CLI**: Removed `--json`, `devices`, and `open` (run `tailremote` with no arguments to open the window). `tailremote status` now expands version, displays, active sessions, and Tailnet peers in one plain-text view, and `tailremote update` upgrades in place.

### Fixes
- **Android Chrome + Retina macOS**: Probe and upgrade HEVC `level-id` so Android Chrome no longer clamps Retina Mac capture down to 922x598.
- **Windows audio**: Auto-reopen WASAPI loopback on `AUDCLNT_E_DEVICE_INVALIDATED` (display wake / resolution switch) and keep web Sound button state in sync.
- **macOS**: Fixed background Tailscale peer refresh flicker in LAN-only Direct Network mode (#8).
- **Windows**: Fixed physical display adapter resolution via CCD on hybrid-GPU laptops (#7).
- **Windows**: Direct-launch the user's default browser via `AssocQueryStringW(ASSOCF_IS_PROTOCOL)` to avoid the Windows 11 "Select an app to open this 'https' link" prompt with Firefox and other non-Chromium browsers.
- **macOS & Windows**: Added a brief grace window on wake / network switch so transient Tailscale blips do not flash disconnect errors.
- **Web**: Stripped dangling `<link rel="modulepreload">` tags from release bundles (eliminating console 404s on load).

## v1.0.2 (2026-12-07)

### Highlights
- **Instant sharp Frame 0 & overhauled congestion control**: 12 Mbps LAN startup with crisp idle keyframes on macOS, 72% lower P95 queue delay, and eliminated 4K semi-idle bitrate starvation.
- **Native image & rich HTML clipboard**: Preserved images and rich HTML across macOS, Windows, and web viewer paste without breaking remote clipboard ownership.
- **One-click "Copy for AI" troubleshooting**: Concise plain-language error cards across macOS, Windows, and web with a sanitized diagnostic bundle referencing `SKILL.md`.

### Fixes
- **macOS & Web**: Fixed >4K Retina codec negotiation so high-DPI displays no longer fall back to 720p.
- **Windows**: Fixed Tailscale Serve 403 errors for non-admin users via Win32 SCM status checks and `net.selfIps`.
- **Windows**: Restored the fullscreen button in Chromium `--app=` standalone windows and replaced raster badges with crisp Direct2D vectors.
- **macOS**: Handled stale `/usr/local/bin/tailscale` wrapper scripts cleanly.

## v1.0.1 (2026-12-07)

### Highlights
- **Lower end-to-end latency**: Decoupled A/V sync, 1 ms Windows capture/pacing, and split hover mouse movement onto an unreliable unordered DataChannel (`PR-SCTP`) to eliminate head-of-line blocking on lossy Wi-Fi.
- **Smarter large-file transfer pacing**: Dynamically throttles HTTP file uploads (`HTTPTransferPacer`) when TailRTC GCC detects congestion during an active desktop session, restoring full speed once clear.
- **Native image & file paste**: Browser `paste` event now handles images (including TIFF) and Finder/Explorer file paste cleanly.

### Fixes
- **Web**: Instant sharp recovery when returning to a backgrounded browser tab or macOS fullscreen Space.
- **macOS**: Fixed bottom-bar updater layout bounce and refreshed `latest.json` before retrying failed updates.

## v1.0.0 (2026-12-06)

### Highlights
- **Custom pure-C WebRTC engine (`TailRTC`)**: Hardware-accelerated HEVC/H.264 video (`VideoToolbox`, NVENC, AMF, QuickSync), Opus audio, congestion control, and data channels with zero `libwebrtc` dependency.
- **Zero-framework native hosts**: Pure AppKit + `Network.framework` (`TailHTTP`) on macOS (signed & notarized `.dmg`), and pure Win32/Direct2D + Winsock2 (`TailHTTP`) on Windows (GlobalSign EV-signed installer).
- **In-session hot display switching & virtual displays**: Native HiDPI virtual displays on headless Macs, 1-click signed virtual display driver on Windows, and seamless display switching without reconnecting.
- **Desktop & touch viewer**: Frameless desktop app window, GPU local cursor and touch dock on phones/tablets, 3-zone drag-and-drop file transfer, and optional Lock Screen / UAC unlock helper.
- **CLI & AI agent ready**: `tailremote` CLI and `SKILL.md`.
