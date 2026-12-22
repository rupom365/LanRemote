# LanRemote security

## Hosting an Android phone

Anyone who knows the phone's host password and is in the same local network can see and use the phone. Choose a password you use nowhere else, and not your screen lock. The phone answers only devices in the same Wi-Fi, Ethernet, hotspot or USB subnet, and other Mesh devices if you turn Mesh on. It refuses mobile networks and other VPNs. Never forward its port.

**Sign-in.** Over HTTP or HTTPS, the password is never sent. The browser and the phone prove to each other that they know it (SCRAM with SHA-256 and 120,000 PBKDF2 rounds). The proofs cover the WebRTC keys, so a device in between cannot read or change the video and input without the password. Two limits remain. Without HTTPS, somebody who can modify traffic on your network could replace the page itself and capture what you type into it, and somebody who records a sign-in can try passwords against it offline. So use a long password, or HTTPS. The phone stores only values that cannot be used to sign in. After five wrong attempts a minute from one address, or 40 in total, it refuses more for a minute.

**HTTPS.** The phone creates its own certificate authority. The key stays in the Android Keystore and cannot be copied from the phone. The certificate may only vouch for private IPv4 ranges and the Mesh range 100.96.0.0/12. Still, install it only after comparing the fingerprint with the one on the phone, for the current user, and remove it from computers that no longer use the phone. **Replace** makes a new one if you doubt the old one. With HTTPS on, the plain address only shows how to install the certificate. Nobody can sign in there. If a computer that already trusts the phone shows that page again, do not install another certificate before you have checked the phone.

**Local network.** On by default. Turn off **Available on your network** to close the phone's port on Wi-Fi, Ethernet, hotspot and USB tethering and stop answering discovery there. Its local session ends at once.

**Mesh.** Off by default. Cloudflare's app and your Cloudflare policies decide which devices reach the phone. Any of them can then try the password. The phone recognizes Mesh by its address range on a VPN connection and cannot verify who runs that VPN.

**Cursor.** With direct control, the viewer is told whether a button, text field or slider is under the mouse, and its outline. It never receives text through this. View-only viewers cannot ask.

**Remembered computers.** "Stay signed in" stores a random key in that browser. Use it only on computers you control. Remove a computer under **Control this phone**, which also ends its session, or change the password to remove all of them.

**What a viewer can do.** With **Allow control** on, everything you can do with the phone in your hand, except that apps may hide protected content. A locked phone shows its lock screen and still needs its PIN, pattern or password. With it off, a viewer can only watch. A notification shows who is connected and can end the session.

**Direct control** runs a small helper with the permissions of Android's debugging shell. It opens no port, accepts calls only from LanRemote and offers only what hosting needs: showing the display, touch, keys, text, display power, the kind of item at a point, keeping the screen on, and the phone's sound. If you let it start after a restart, LanRemote keeps its own debugging key in the Android Keystore and turns Wireless debugging on for a few seconds when the phone has restarted. During setup, allow only the question with the fingerprint that LanRemote shows, and do it on your own network. Android normally forgets debugging approvals after seven days. This option turns that off for every computer you have approved, and switching the option off in LanRemote restores it. To remove the key as well, use **Revoke USB debugging authorizations** in Developer options. USB debugging itself lets a computer you approve control the phone, so accept that question only for your own computers.

**Sound.** While a computer is connected and has chosen to hear it, the helper records what the phone plays, the way scrcpy does, and LanRemote sends it in the same encrypted session as the picture. It never records the microphone. Apps that forbid recording are left out. Choosing **Only on the phone** stops the recording, and so does the end of the session.

**Without direct control** LanRemote uses screen casting and, for touch and typing, the LanRemote touch control accessibility service. The service does not read window content or the text in fields. Turn it off in Android settings when you do not need it.

## Desktop hosting

Use only on networks you trust. The Windows host accepts local and private source addresses, including link-local and shared address space. A VPN or routed private network can also qualify. The address filter does not establish identity or guarantee that a peer is physically on your Wi-Fi.

The default transport is **unencrypted HTTP**. Enable [HTTPS](README.md#https-on-lan-and-mesh) on trusted hardware before sending credentials. With HTTP, the following risks apply. A network observer can read credentials, session cookies and transfers. A person able to modify HTTP can replace the viewer. WebRTC media encryption does not protect the HTTP exchange. Avoid public Wi-Fi, reverse proxies, port forwarding and reused passwords.

A new host requires a password. Windows stores a salted PBKDF2 hash. A successful sign-in gets an individual HttpOnly, SameSite=Strict session cookie. Login records expire after 12 hours or on host restart. Already established streams can continue until disconnected. Legacy shared cookies are no longer accepted. Android can separately save the password with Keystore encryption.

**Trusted devices** use per-PC P-256 signing keys. Windows stores approved public keys and display names. Android signs with Android Keystore. Browsers keep an exportable secret in IndexedDB for the viewer origin. A copied browser profile or malicious viewer script can compromise that key. Treat device names as unverified. Compare the complete displayed key fingerprint before approving. A matching IP address grants no trust. Pairing does not encrypt HTTP or protect against an active relay.

Sign out invalidates the current login. **Sign out all devices** and password changes invalidate sessions but preserve approvals. Revoke a lost device in Windows Security and change the password if it was saved or exposed. **Forget all sign-ins** clears the phone's local credentials. Removing an approval cannot prevent sign-in with a known password.

Local network access and Mesh access are separate switches. A route that is off rejects connections before the TCP handshake completes, so its addresses look closed, and the discovery port closes with local network access. Turning a route off ends its sessions and sign-ins. Mesh is optional and off by default. Mesh traffic uses the external Cloudflare clients. Mesh routing does not enable HTTPS. Apply HTTPS separately. Android checks for a VPN, a Mesh-range source and a route before signing. These checks cannot authenticate the VPN provider or the PC. Use an enrolled, trusted VPN and restrict network policy to the intended devices. The Windows host checks the local adapter, both address ranges and, for key login, a separate per-device grant. Key login uses a distinct signed challenge and a session bound to the remote Mesh IP. Mesh pairing has its own two-minute window. The PC must approve the matching code before the key can sign in. Password sign-in over Mesh is opt-in. It gives viewers the enabled Mesh permissions without a device grant. Revoking a key cannot block someone with a valid password. Disable password sign-in and rotate the password if compromised. Browser keys are origin-specific. Use only trusted devices and networks. The local address remains usable when Mesh is off. Viewers with mouse and keyboard permissions have substantial control over the PC. Only grant them to people you trust.

The local control API listens on 127.0.0.1:17591. Local applications can change host settings. Keep untrusted software off the host. Discovery publishes the PC name and connection metadata to nearby devices and can be turned off under Network.

## Controlling other devices

**Devices** on Windows and the device list on Android show what answers on your network. Names and types come from the devices themselves and prove nothing. Add only devices you recognize, and enter a password only for a device you opened yourself.

On Windows, each device runs in its own window with Microsoft Edge WebView2. The device supplies the page. It can use the clipboard only if it is a computer, cannot use the camera, microphone or location, and cannot open other sites inside the window. Links open in your browser after a click. Windows shows the device's address in the window's title, but everything inside the window is drawn by the device. Sign-ins you chose to keep are stored in `%LOCALAPPDATA%\LanRemote\Viewer`, in a folder for each device, the list in `devices.json` beside it. Removing a device deletes its sign-in. Uninstalling LanRemote does not.

A device that has answered over HTTPS is remembered as such. If it later offers only plain HTTP, Windows asks before it opens it, and so does Android for a phone. Say no unless you turned HTTPS off there yourself.

**Trust** fetches a phone's certificate and shows its fingerprint. Compare it with the one in LanRemote on the phone before you accept. LanRemote then adds the certificate authority to your Windows account, not to the whole PC, and it applies to your browsers too. It accepts only certificates that are limited to private network and Mesh addresses, and only for HTTPS. To undo it, open `certmgr.msc` and remove it under **Trusted Root Certification Authorities**.

## Release checks

Starting in 3.1.0, the apps request the latest public release metadata from GitHub over HTTPS. GitHub receives the connection IP and request metadata. Update checks send no pairing keys, password, screen contents or host configuration. An internet outage does not prevent local use. Packages are checked against the release asset digest supplied by GitHub. This relies on the security of the publisher’s account and GitHub. Android also verifies the installed app’s signing identity before opening the system installer.

## Native macOS and Linux hosts

Hosting starts only after choosing an interface and granting capture access. The listener is bound to one private IPv4 address. It accepts LAN peers on LAN or Mesh-range peers on Mesh. The interface filter cannot establish organization membership. Restrict routes and participants in Cloudflare. Match the approval code over a separate trusted channel. LAN and Mesh trust are separate grants.

Sharing grants access to the selected screen and, if enabled, audio and **system-wide** remote input. Input can affect applications outside the visible capture. Avoid entering secrets while sharing. Stop sharing before leaving the computer. Choose HTTPS for encrypted sign-in and signaling. The native host stores approved public keys under the current user's application data. The session password is held in memory only. Revoke any key you no longer recognize.

Windows artifacts are unsigned. Android release builds use the dedicated release key. Mac and Linux packages have no publisher signature or Apple notarization. GitHub Actions builds packages and publishes stable releases from version tags.
