# LanRemote security

Use only on networks you trust. The Windows host accepts local and private source addresses, including link-local and shared address space. A VPN or routed private network can also qualify. The address filter does not establish identity or guarantee that a peer is physically on your Wi-Fi.

The default transport is **unencrypted HTTP**. Enable [HTTPS](README.md#https-on-lan-and-mesh) on trusted hardware before sending credentials. With HTTP, the following risks apply. A network observer can read credentials, session cookies and transfers. A person able to modify HTTP can replace the viewer. WebRTC media encryption does not protect the HTTP exchange. Avoid public Wi-Fi, reverse proxies, port forwarding and reused passwords.

A new host requires a password. Windows stores a salted PBKDF2 hash. A successful sign-in gets an individual HttpOnly, SameSite=Strict session cookie. Login records expire after 12 hours or on host restart. Already established streams can continue until disconnected. Legacy shared cookies are no longer accepted. Android can separately save the password with Keystore encryption.

**Trusted devices** use per-PC P-256 signing keys. Windows stores approved public keys and display names. Android signs with Android Keystore. Browsers keep an exportable secret in IndexedDB for the viewer origin. A copied browser profile or malicious viewer script can compromise that key. Treat device names as unverified. Compare the complete displayed key fingerprint before approving. A matching IP address grants no trust. Pairing does not encrypt HTTP or protect against an active relay.

Sign out invalidates the current login. **Sign out all devices** and password changes invalidate sessions but preserve approvals. Revoke a lost device in Windows Security and change the password if it was saved or exposed. **Forget all sign-ins** clears the phone's local credentials. Removing an approval cannot prevent sign-in with a known password.

Mesh is optional and off by default. Mesh traffic uses the external Cloudflare clients. Mesh routing does not enable HTTPS. Apply HTTPS separately. Android checks for a VPN, a Mesh-range source and a route before signing. These checks cannot authenticate the VPN provider or the PC. Use an enrolled, trusted VPN and restrict network policy to the intended devices. The Windows host checks the local adapter, both address ranges and, for key login, a separate per-device grant. Key login uses a distinct signed challenge and a session bound to the remote Mesh IP. Mesh pairing has its own two-minute window. The PC must approve the matching code before the key can sign in. Password sign-in over Mesh is opt-in. It gives viewers the enabled Mesh permissions without a device grant. Revoking a key cannot block someone with a valid password. Disable password sign-in and rotate the password if compromised. Browser keys are origin-specific. Use only trusted devices and networks. The local address remains usable when Mesh is off. Viewers with mouse and keyboard permissions have substantial control over the PC. Only grant them to people you trust.

The local control API listens on 127.0.0.1:17591. Local applications can change host settings. Keep untrusted software off the host. Discovery publishes the PC name and connection metadata to nearby devices and can be turned off under Network.

## Release checks

Starting in 3.1.0, the apps request the latest public release metadata from GitHub over HTTPS. GitHub receives the connection IP and request metadata. Update checks send no pairing keys, password, screen contents or host configuration. An internet outage does not prevent local use. Packages are checked against the release asset digest supplied by GitHub. This relies on the security of the publisher’s account and GitHub. Android also verifies the installed app’s signing identity before opening the system installer.

## Native macOS and Linux hosts

Hosting starts only after choosing an interface and granting capture access. The listener is bound to one private IPv4 address. It accepts LAN peers on LAN or Mesh-range peers on Mesh. The interface filter cannot establish organization membership. Restrict routes and participants in Cloudflare. Match the approval code over a separate trusted channel. LAN and Mesh trust are separate grants.

Sharing grants access to the selected screen and, if enabled, audio and **system-wide** remote input. Input can affect applications outside the visible capture. Avoid entering secrets while sharing. Stop sharing before leaving the computer. Choose HTTPS for encrypted sign-in and signaling. The native host stores approved public keys under the current user's application data. The session password is held in memory only. Revoke any key you no longer recognize.

Windows artifacts are unsigned. Android release builds use the dedicated release key. Mac and Linux packages have no publisher signature or Apple notarization. GitHub Actions builds packages and publishes stable releases from version tags.
