# LanRemote

Control a Windows PC from a browser or Android device on a trusted local network. The Windows host serves the viewer itself and streams directly over WebRTC. No cloud account, relay, Tailscale setup or session link is required.

## Downloads

[Windows installers and ZIPs, Android APKs, macOS disk images, Linux packages and checksums](https://github.com/rupom365/LanRemote/releases/latest)

For Windows 3.1.0 choose x64 on 64-bit Windows and x86 on 32-bit Windows. The binaries are unsigned. Run setup over the same architecture to preserve settings. For Android 3.1.0 choose the signed universal APK or your CPU ABI. Android 1.5.0 can update in place. Earlier package names require a separate install and fresh pairing. The local dist folder is generated during packaging and is excluded from Git.

## Updates

Install 3.1.0 manually once if you have an earlier version. While the desktop panel or Android Computers screen is open, LanRemote checks the public GitHub stable release daily when idle. Ignore pauses reminders for that release for seven days. A newer release has its own reminder. Choose About → Check for updates at any time, including during the pause. Android puts About in Computers settings.

Downloads start only after confirmation. The app checks the package against the GitHub SHA-256 digest. Finish installation with your operating system. Windows portable users extract the ZIP to a separate folder. Stop sharing before replacing files. Local connections remain available without internet access.

## macOS and Linux

[Installation, desktop permissions and pairing](docs/DESKTOP.md) · [Native downloads](https://github.com/rupom365/LanRemote/releases/tag/v3.1.0)

Native AppKit and GTK hosts share one display with one viewer at a time. The viewer opens in the system browser. Linux packages use system multimedia libraries. Pair again when upgrading from the Electron preview.

## Connect

1. Run the Windows installer in `dist`, or extract the portable ZIP into its own folder and open `LanRemote.exe`. Keep the Web folder beside it.
2. Select **Set password** on the dashboard. Choose a unique password for LanRemote. Start with Windows defaults to on. Change this under **General**.
3. On the same network, scan the dashboard QR code or type the displayed address into a browser. For example, use `http://192.168.1.42:7575` with your PC's actual address. Sign in with the LanRemote password.
4. On Android 8 or later, you can also install the release APK from `dist`. Select a discovered PC or choose **Add by IP** and enter its private IPv4 address and port. Choose **Connect**. The app saves the PC after sign-in.

**Use trusted networks only.** The viewer and login use plain HTTP. Anyone able to intercept that traffic could obtain the password or cookie. Keep password protection enabled. Never forward the port to the internet. See [Security](SECURITY.md).

## Trusted devices

1. Keep **Require a password** on and disconnect active viewers. In Windows, open **Security > Trusted devices > Add device**. Pairing opens for two minutes and temporarily blocks new streams.
2. Open the PC on Android or in a browser. Choose **Pair with PC** on the sign-in screen. If a browser already has a session, sign out first.
3. Compare all three groups of the code on both screens. On Windows choose **Review > Approve** only if they match. Otherwise cancel. On the other device choose **Connect**.
4. Reconnect using the same saved PC or browser profile and address. A change to the phone's IP does not affect trust. A new browser profile, clearing site data, forgetting a PC or changing the PC address may require pairing again.

Use **Revoke** beside a device in Security to end its key-based sessions and require the password again. **Sign out all** ends sessions but leaves device approvals in place. If you lose a device with a saved password, revoke its trust and change the password.

## Optional Cloudflare Mesh access

Local **Connect** continues to work without VPN software. **Via Mesh** is a separate Android connection that uses the saved PC's trusted key. There is no automatic fallback. No public hostname, Internet-facing listener or forwarded port is needed.

1. Local pairing is optional. Keep password protection on. Disconnect viewers before granting permissions.
2. Enroll [Cloudflare One on Windows](https://developers.cloudflare.com/cloudflare-one/team-and-resources/devices/cloudflare-one-client/download/) and [Cloudflare One Agent on Android](https://play.google.com/store/apps/details?id=com.cloudflare.cloudflareoneagent) in the same team.
3. Follow [Cloudflare's device-to-device guide](https://developers.cloudflare.com/mesh/guides/connect-client-devices/). Use a dedicated profile for the intended participants. Enable Traffic and DNS, unique device IPs and inbound device connectivity. Route the default Mesh pool 100.96.0.0/12 through Cloudflare. Include mode can keep other IP traffic outside the tunnel. DNS-only mode and an exclusion covering 100.64.0.0/10 prevent Mesh connections. Restrict access to the intended devices in Cloudflare. Do not make organization-wide changes for a single pair of devices.
4. In Windows **Cloudflare Mesh**, enable Mesh. For an existing trusted phone, enable its device grant. For a new phone or browser, click **Pair device**. Open the displayed Mesh URL in a browser or enter it as the primary address in Android. Select **Pair with PC** and compare the code on both screens. A person at the PC must choose **Review > Approve** within two minutes, then the viewer can connect. This grants both local and Mesh trust to the public key. A different browser profile or origin requires its own pairing. Input, audio, clipboard and transfers start off. Security permissions also apply. Turning off Mesh ends remote sessions. Turning off a device's Mesh grant preserves its local trust.
5. Copy the PC Mesh address. On Android open the saved PC's **More > Edit**, keep the original local address, enter the optional Mesh address and save. Tap **Via Mesh** when both Cloudflare clients are connected. Use **Connect** for local access. The online indicator checks the local address.
6. Test from mobile data with Wi-Fi off. Confirm a Mesh session appears on the Windows dashboard. Stop the VPN and verify the viewer closes. If the PC has no Mesh address, verify both clients have unique IPs in the supported range and that Windows sees a Cloudflare or WARP adapter. WebRTC requires UDP as well as the host's TCP port.

Only the default Cloudflare Mesh IPv4 range is supported. The host reserves that range for Mesh even when another VPN uses overlapping addresses. Pairing over Mesh requires explicit Windows approval. Password-only Mesh access is blocked.

## Controls

- **Dashboard** turns access on or off and disconnects individual viewers.
- **Security** changes the password, signs out every device and manages input, clipboard and file permissions separately. Turn off all three for watching only.
- **Network** selects the TCP port and controls discovery. Use ports 1024–65535 except 17591 and 47575. After a port change, use the new address and edit saved PCs.
- **Display** lists monitors and offers an optional virtual display. Installing its driver requires a user-initiated GitHub download and Windows approval. Normal streaming works offline.
- **General** manages startup, optional Windows service access and quitting. Closing the panel leaves the tray host running.

## Mobile controls and sound

Use Windows 2.5 and Android 1.5 together. The Windows host serves the viewer and the phone supplies the keyboard. Reconnect after updating both.

- **Show controls** by tapping the center of the top edge in portrait or the center of the right edge in landscape. The toolbar, edge handle and rotation control fade when idle. Unpin the toolbar to allow it to hide.
- **Scroll** by swiping vertically with one finger. Trackpad mode scrolls at the cursor, direct mode scrolls under your finger. Hold for half a second before dragging. Tap the fps or Data Saver control to adjust speed or restore pointer-only swipes. Two-finger scrolling works in either mode.
- **Type** by clicking a text field on the remote PC. In trackpad mode, move the pointer over the field first. Android opens your normal keyboard when Windows reports an editor or text cursor. Some apps draw their own controls, so detection can miss a field or activate over selectable text.
- **Show PC keys** with the keyboard icon. Tap it again to hide the shortcut rows. Android Back dismisses the phone keyboard. View-only sessions disable typing.
- **Play PC sound** with the speaker icon. If a browser blocks automatic playback, tap the remote screen or speaker. Check the phone's media volume and the PC's default media output. Windows follows changes to the default output. An app routed to a different output may be silent.

## Android rotation

Open the sliders in the upper right of **Computers**. Turn on **Auto-rotate in LanRemote** to use the phone sensor even when system rotation is off. Leave it off to follow Android. Enable **Lock when connected** to keep the angle you start each session with. Tap **Save**.

During a session, tap the rotation or padlock button at the edge of the screen to lock or unlock the current orientation. Drag the button to either edge to keep it clear of the remote controls. Unlocking resumes your chosen rotation mode. Changing the mode in this menu also unlocks the session and saves the mode for next time. The lock setting for future sessions stays unchanged.

## Touch

Tap to click and tap with two fingers to right-click. Move two fingers together to scroll, pinch to zoom and move three fingers to pan. In trackpad mode, hold briefly before dragging. In direct mode, touch and drag where you want to move an item. The mouse button switches modes. Open the keyboard for Ctrl, Alt, Win, Esc, Tab and arrows.

The Android **More** menu lets you edit or forget a PC and send Wake-on-LAN after a successful connection supplies the adapter details. Waking requires a compatible PC and network. **Settings** controls theme, discovery, screen timeout, default port and clearing saved sign-ins.

If a PC is missing, check discovery, Windows Firewall and Wi-Fi guest isolation. Try adding the Wi-Fi or Ethernet address manually. The default viewer port is TCP 7575 and discovery uses UDP 47575. WebRTC also needs direct connectivity between the devices.

## Development and credit

See [build instructions](docs/DEVELOPMENT.md), [Windows CLI](windows/README.md) and [host API](docs/handoff/API.md). The native Mac and Linux hosts live in `desktop/`. The inherited macOS and Linux hosts still use the old authentication protocol and may be incompatible with this viewer. Upstream documentation and translations describe TailRemote.

LanRemote is a fork of [TailRemote by Lewis Orton and contributors](https://github.com/LewisOrton/tailremote), licensed under [AGPL-3.0](LICENSE). See [third-party licenses](THIRD_PARTY_LICENSES.md).
