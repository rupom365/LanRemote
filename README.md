[![LanRemote — remote desktop over your own network for Windows, macOS, Linux and Android](docs/assets/lanremote-cover.png)](https://lanremote.rupom.dev/)

# LanRemote

**Control a Windows, Mac or Linux computer from Android or a web browser.** LanRemote streams your desktop and computer audio over WebRTC. On a trusted local network, the host serves the viewer directly. You can connect without a cloud account, VPN or relay.

[**Download for your device**](https://lanremote.rupom.dev/#downloads) · [Latest GitHub release](https://github.com/rupom365/LanRemote/releases/latest) · [User guide](https://lanremote.rupom.dev/guide) · [Cloudflare Mesh setup](https://lanremote.rupom.dev/mesh) · [Privacy & security](https://lanremote.rupom.dev/security)

## Downloads

| Device | What to use | What you can do |
| --- | --- | --- |
| Windows | x64 or x86 installer, or portable ZIP | Share your PC, manage viewers and control access to input, clipboard, files and audio. |
| macOS 13+ | Apple Silicon or Intel DMG | Share a display with optional sound and remote input. Open another computer in your browser. |
| Linux x64 | DEB, RPM or AppImage | Host an X11 or Wayland desktop using GTK and GStreamer. System libraries are required. |
| Android 8+ | Signed universal APK or an architecture-specific APK | Control PCs and other Android phones, type with your phone keyboard and wake compatible PCs. Use your phone from a computer or another phone with a password. |
| Browser | Open the host address directly | Connect from another device without installing a viewer. |

[Download all packages and SHA-256 checksums](https://github.com/rupom365/LanRemote/releases/latest) · [Mac and Linux requirements](docs/DESKTOP.md) · [Release history](CHANGELOG.md)

Windows and Linux packages are unsigned. Mac builds are ad hoc signed and do not have Apple notarization. Android uses the package `dev.rupom.lanremote`. If you are switching from an older package name, pair again and revoke the old device key.

## Control your Android phone from a computer

Set it up once. After that, open the phone's address in a browser and use the phone as if it were in your hand. There is no pairing and nothing to approve each time.

1. On the phone, open LanRemote, choose **Control this phone**, pick a password of at least eight characters and turn hosting on.
2. On a computer in the same network, open the address the phone shows, for example `http://192.168.1.23:7575`. On Windows, open **Devices** in LanRemote instead. It finds the phone and opens it in [its own window](#your-devices-on-windows). LanRemote on another Android device lists it under **Nearby devices**.
3. Enter the password. **Stay signed in on this computer** connects with one click, or by itself, next time.

Hosting stays on in the background and comes back after an app update or a restart of the phone.

### From another Android phone

Choose the phone under **Nearby devices** or add its address with **Add device**, then tap **Connect**. The other phone fills the screen and turns with it. Android's Back goes to the other phone. Pull the handle at the right edge for its Home and Recent buttons, the menu and **Disconnect**. Screenshots go to Pictures/LanRemote on Android 10 and later.

### Direct control (recommended)

By default Android treats the connection as screen casting. It asks for consent, shows a casting icon and, on recent versions, stops when the phone locks. Touch then needs the **LanRemote touch control** accessibility service.

Direct control removes all of that. Like [scrcpy](https://github.com/Genymobile/scrcpy), it uses Android's debugging permissions. The phone can be used while locked, you can enter its PIN from the computer, and you can turn the phone's own display off while you work.

1. On the phone, open **About phone** and tap **Build number** seven times. In **Developer options** turn on **USB debugging**. On Xiaomi, Redmi and POCO phones also turn on **USB debugging (Security settings)**.
2. Connect the phone to the computer by USB and accept the debugging question.
3. Run [`android/phone-setup.ps1`](android/phone-setup.ps1) with PowerShell and follow its steps. It needs `adb` from [Android SDK Platform-Tools](https://developer.android.com/tools/releases/platform-tools).

On Android 11 and later the last step lets the phone start direct control by itself after a restart. On older versions, run the script again after a restart. Keep USB debugging on. If LanRemote was stopped, opening it brings hosting back.

### Keep it reachable

Some phones pause apps when the screen goes off, and then no computer can connect. **Control this phone** shows **Keep it reachable** when that can happen. On Xiaomi, Redmi and POCO phones set the battery option to **No restrictions** and turn on **Autostart** for LanRemote.

### Sound

With direct control, the phone's sound comes to the computer as well. Choose where it plays with the sound button in the strip of the phone window, or under **Sound** in the menu:

- **Only on this computer.** The phone stays silent, as with headphones. Android 12 and later.
- **On the phone and this computer.** Android 13 and later.
- **Only on the phone.** No sound is sent.

Each computer remembers its choice. A computer that may only watch leaves the sound on the phone. Apps that forbid recording, such as some calls and streaming apps, play only on the phone.

### Keep the phone awake

**Keep the phone awake** under **Control this phone** stops the screen from turning off by itself while a computer is connected. It is on by default. Turn it off to let the phone's usual screen timeout apply, which ends the picture when the screen goes dark.

### HTTPS

Video, touch and typing are always encrypted, and the password is never sent. HTTPS also protects the page itself. Turn on **HTTPS on your local network** under **Encryption**. Each computer has to trust the phone once:

1. Open the phone's address. It shows a page with the certificate and the steps.
2. Compare the certificate's SHA-256 fingerprint with the one in LanRemote on the phone.
3. Install it for the current user, restart the browser and open the address again.

The certificate can only vouch for private network and Mesh addresses, never for a website. A new address on the same phone needs no new certificate. After switching between HTTP and HTTPS, enter the password again, because browsers keep the two apart.

### Away from home with Cloudflare Mesh

Connect the phone and the computer to the same [Cloudflare Mesh](#optional-cloudflare-mesh-access) with the Cloudflare One app. Then turn on **Available over Mesh** under **Control this phone** and open the address that starts with `100.` on the computer. In LanRemote on another Android device, enter it as the Mesh address. The password is always required, and HTTPS over Mesh is a separate switch. Android runs one VPN at a time, so Mesh does not work next to another VPN app.

### In the browser

| Action | Result on the phone |
|---|---|
| Click, hold or drag | Tap, long-press or swipe |
| Scroll wheel, or Ctrl + wheel | Scroll, or pinch to zoom |
| Move the mouse | With direct control, the cursor shows what is under it: a button, a text field, a slider or nothing |
| Type or paste | Text goes into the selected field. Tap a field first. |
| Right-click or Esc | Back |
| Alt+H, Alt+R, Alt+N | Home, recent apps, notifications |
| Alt+P, Alt+↑, Alt+↓ | Power, volume up, volume down |
| Alt+S, Alt+Enter | Save a screenshot, full screen |

The menu can open the phone in its own window without browser controls. Click the delay for frame rate and data rate. For the lowest delay, connect the computer by Ethernet or 5 GHz Wi-Fi. If the phone cannot encode fast enough, LanRemote lowers the picture size instead of letting the delay grow. The browser must support H.264, which all current major browsers do.

One computer can use the phone at a time. Another one can take over after signing in. Ending the connection leaves the phone as it was found: locked again if it was locked. File transfer is not included, and sound needs direct control. Apps that block screenshots, such as banking apps, appear black. Read the [security notes](SECURITY.md) first.

## Your devices on Windows

**Devices** in LanRemote for Windows keeps the phones and computers you control. Pick one under **Nearby**, or choose **Add device** and enter its address.

- **A phone** opens as a phone on your desktop: its screen and frame, without a window around it. The two keys on the left of its frame save a screenshot and show or hide a strip above the phone with Back, Home, Recent, the menu, a pin that keeps it above all other windows, minimize and close. Drag the frame to move the phone and a corner to resize it.
- **A computer** opens in an ordinary window with full-screen support. To keep it above other windows, right-click its title bar and choose **Keep on top**.

Use **⋯** beside a device to rename it, change its address or remove it together with its saved sign-in.

A phone that uses HTTPS shows **Trust**. Compare the fingerprint with the one in LanRemote on the phone before you accept. The windows use Microsoft Edge WebView2, which is part of Windows 11 and most Windows 10 installations. Without it, devices open in your browser. The Mac and Linux apps open devices in the browser.

## Connect

1. **Start the host.** On Windows, open LanRemote, set a unique password and enable **Remote access**. For the portable build, extract the ZIP and keep the Web folder beside `LanRemote.exe`. On Mac or Linux, select the network address and display, set a LAN password and choose **Start sharing**.
2. **Open the viewer.** From another device on the same trusted network, open the host’s full address in a browser. On Android, pick a discovered device or use **Add device**. On Windows, use [**Devices**](#your-devices-on-windows). Use your own host address, for example `http://192.168.1.42:7575`.
3. **Sign in.** Enter your LanRemote password. For a personal device, you can [pair a trusted key](#trusted-devices) for future connections. Away from home, use [Cloudflare Mesh](#optional-cloudflare-mesh-access).

> [!WARNING]
> HTTP is the default. Enable [HTTPS](#https-on-lan-and-mesh) to protect the viewer, password, cookies and files. Use trusted networks, keep password protection enabled and never forward the host port to the public internet. Read the [security notes](SECURITY.md) before sharing.

<details>
<summary>See the Windows dashboard and Android viewer setup</summary>

<p>
  <img src="site/public/dashboard.png" width="67%" alt="Windows dashboard with an example LAN address, QR code and access controls">
  <img src="site/public/phone.png" width="21%" alt="Android Computers screen with Add computer and nearby PC discovery">
</p>

The address and QR code in this example are illustrative. Use the address on your own dashboard.

</details>

## Updates

Install 3.1.0 or later once to enable daily GitHub release checks. Choose **About → Check for updates** to check manually. Android puts About in Computers settings. **Ignore** pauses reminders for that version for seven days.

Downloads start only after confirmation. The app checks the file against GitHub’s SHA-256 digest. Stop sharing before replacing files and finish installation with your operating system. For a portable Windows update, extract the new ZIP to a separate folder.

## macOS and Linux

Native AppKit and GTK hosts share one display with one viewer at a time. Keep the app open during sharing. The viewer opens in your default browser. Pair again when upgrading from the Electron preview. See [desktop installation and permissions](docs/DESKTOP.md) for system requirements and platform limits.

## Trusted devices

1. Keep **Require a password** on and disconnect active viewers. In Windows, open **Security > Trusted devices > Add device**. Pairing opens for two minutes and temporarily blocks new streams.
2. Open the PC on Android or in a browser. Choose **Pair with PC** on the sign-in screen. If a browser already has a session, sign out first.
3. Compare all three groups of the code on both screens. On Windows choose **Review > Approve** only if they match. Otherwise cancel. On the other device choose **Connect**.
4. Reconnect using the same saved PC or browser profile and address. A change to the phone's IP does not affect trust. A new browser profile, clearing site data, forgetting a PC or changing the PC address may require pairing again.

Use **Revoke** beside a device in Security to end its key-based sessions and require the password again. **Sign out all** ends sessions but leaves device approvals in place. If you lose a device with a saved password, revoke its trust and change the password.

## HTTPS on LAN and Mesh

1. Connect the host to every network you intend to use. On Windows, disconnect viewers and open **Network → Encryption**. Set **Require HTTPS on LAN** and **Require HTTPS on Mesh** independently. Both addresses use the same port. Each address accepts only its selected protocol. On macOS or Linux choose HTTP or HTTPS separately in the LAN and Mesh menus before sharing one address at a time.
2. On Windows choose **Export** beside **Public CA certificate**, then **Copy full** for the SHA-256 fingerprint. On Mac or Linux choose **Show public CA certificate** and select the file named for the shared IP. Transfer only the public `.crt` through a trusted channel. Verify its full SHA-256 against the host before installation. Use `Get-FileHash .\lanremote-ca.crt -Algorithm SHA256` on Windows or `shasum -a 256 FILE.crt` on macOS.
3. Install on each viewer. On Android search Settings for **Install a certificate → CA certificate**. On a computer use the current user's trusted root store or your browser's certificate manager. A root can affect other apps. Only install a certificate from your own verified PC. The host needs no viewer certificate.
4. On Android 3.3, enter the IP in each address field and set the port separately. Each route checks for changes automatically. **Encrypted · HTTPS** means the app verified a TLS connection. **HTTP · No TLS** means the app connection is unencrypted, even if it travels through a VPN. Android can switch to HTTP without prompting when the host stops speaking TLS. Certificate validation errors stop the connection. Use trusted networks and check the tag before entering credentials. For browsers, a 3.3 host redirects a bare `IP:7575` visit to HTTPS when required. Use the full HTTPS address for the safest first connection. If a browser remembers an old HTTPS URL after you disable encryption, open the bare address again. Browser pairings belong to an origin, so pair again after changing schemes. Never bypass a certificate warning or fall back to HTTP on an untrusted network.
5. Certificates cover the IPs present at issuance on Windows, or one selected IP on Mac and Linux. Replace after 180 days or when an address changes. Remove the old CA from viewers and verify and install the replacement. Remove unused roots when you stop using the host.

## Local network and Mesh access

Every host has two separate switches, so you decide where it can be reached:

- **Windows:** **Network → Local network access** and **Cloudflare Mesh → Allow Mesh connections**. **Remote access** on the Dashboard still turns everything off at once. From a terminal, `lanremote lan local on|off` switches the local network only.
- **Android:** **Available on your network** and **Available over Mesh** under **Control this phone**.
- **Mac and Linux:** tick **Local network**, **Cloudflare Mesh** or both before **Start sharing**. Either can be switched while sharing. Mesh accepts only paired devices unless you tick **Allow password sign-in on Mesh**.

Local network access is on by default and Mesh is off. A route that is off is closed: nothing listens at its addresses, the host does not answer discovery there, and its sessions and sign-ins end at once. With both off, nobody can connect.

## Optional Cloudflare Mesh access

Local **Connect** continues to work without VPN software. **Via Mesh** is a separate Android connection that can use a trusted key or a host-enabled password. There is no automatic fallback. No public hostname, Internet-facing listener or forwarded port is needed.

1. Local pairing is optional. Keep password protection on. Disconnect viewers before granting permissions.
2. Enroll [Cloudflare One on Windows](https://developers.cloudflare.com/cloudflare-one/team-and-resources/devices/cloudflare-one-client/download/) and [Cloudflare One Agent on Android](https://play.google.com/store/apps/details?id=com.cloudflare.cloudflareoneagent) in the same team.
3. Follow [Cloudflare's device-to-device guide](https://developers.cloudflare.com/mesh/guides/connect-client-devices/). Use a dedicated profile for the intended participants. Enable Traffic and DNS, unique device IPs and inbound device connectivity. Route the default Mesh pool 100.96.0.0/12 through Cloudflare. Include mode can keep other IP traffic outside the tunnel. DNS-only mode and an exclusion covering 100.64.0.0/10 prevent Mesh connections. Restrict access to the intended devices in Cloudflare. Do not make organization-wide changes for a single pair of devices.
4. In Windows **Cloudflare Mesh**, enable Mesh. For immediate access without pairing, turn on **Allow password sign-in** and enter the PC password in the viewer. Use a strong unique password. This does not trust the device. To pair instead, disconnect viewers first. For an existing trusted phone, enable its device grant. For a new phone or browser, click **Pair device**. Open the displayed Mesh URL in a browser or enter it as the primary address in Android. Select **Pair with PC** and compare the code on both screens. A person at the PC must choose **Review > Approve** within two minutes, then the viewer can connect. This grants both local and Mesh trust to the public key. A different browser profile or origin requires its own pairing. Input, audio, clipboard and transfers start off. Security permissions also apply. Turning off Mesh ends remote sessions. Turning off a device's Mesh grant preserves its local trust.
5. Copy the PC Mesh address. On Android open the saved PC's **More > Edit**, keep the original local address, enter the optional Mesh address and save. Tap **Via Mesh** when both Cloudflare clients are connected. Use **Connect** for local access. The online indicator checks the local address.
6. Test from mobile data with Wi-Fi off. Confirm a Mesh session appears on the Windows dashboard. Stop the VPN and verify the viewer closes. If the PC has no Mesh address, verify both clients have unique IPs in the supported range and that Windows sees a Cloudflare or WARP adapter. WebRTC requires UDP as well as the host's TCP port.

Only the default Cloudflare Mesh IPv4 range is supported. The host reserves that range for Mesh even when another VPN uses overlapping addresses. Pairing over Mesh requires explicit Windows approval. Password sign-in is off by default. While enabled, anyone who can reach the host through Mesh and knows the password can connect, including a viewer whose key was revoked. Disable it to end current Mesh sessions and restore paired-only access.

## Windows host controls

- **Dashboard** turns access on or off and disconnects individual viewers.
- **Security** changes the password, signs out every device and manages input, clipboard and file permissions separately. Turn off all three for watching only.
- **Network** turns local network access on or off, selects the TCP port and controls discovery. Use ports 1024–65535 except 17591 and 47575. After a port change, use the new address and edit saved PCs.
- **Display** lists monitors and offers an optional virtual display. Installing its driver requires a user-initiated GitHub download and Windows approval. Normal streaming works offline.
- **General** manages startup, optional Windows service access and quitting. Closing the panel leaves the tray host running.

## Mobile controls and sound

The Windows host serves the viewer and the phone supplies the keyboard. Reconnect after updating either app.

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

Leave the PC and Mesh ports blank to use **Settings → Default port** (initially 7575). An explicit port stays fixed when the default changes.

On Android, open **More → Edit** and enter a **Wake IP** to show the power icon next to the three-dot menu. Use the device or subnet broadcast IPv4 address. The optional wake port defaults to UDP 9. Enter the adapter MAC or connect locally once to learn it. The power button sends the magic packet only to the specified destination. Clear the Wake IP to hide the button. The More menu still supports automatic broadcasts to learned adapters. Waking requires a compatible PC and network. **Settings** controls theme, discovery, screen timeout, default port and clearing saved sign-ins.

If a PC is missing, check discovery, Windows Firewall and Wi-Fi guest isolation. Try adding the Wi-Fi or Ethernet address manually. The default viewer port is TCP 7575 and discovery uses UDP 47575. WebRTC also needs direct connectivity between the devices.

## Feedback and contributions

[Search existing issues](https://github.com/rupom365/LanRemote/issues) or [report a bug](https://github.com/rupom365/LanRemote/issues/new). Include the app version, host and viewer platforms, connection type and steps to reproduce the problem. Remove passwords, device codes, IP addresses and QR codes from public reports.

## Development and credit

See [build instructions](docs/DEVELOPMENT.md), [Windows CLI](windows/README.md) and [host API](docs/handoff/API.md). The native Mac and Linux hosts live in `desktop/`. The inherited macOS and Linux hosts still use the old authentication protocol and may be incompatible with this viewer. Upstream documentation and translations describe TailRemote.

LanRemote is a fork of [TailRemote by Lewis Orton and contributors](https://github.com/LewisOrton/tailremote), licensed under [AGPL-3.0](LICENSE). See [third-party licenses](THIRD_PARTY_LICENSES.md).
