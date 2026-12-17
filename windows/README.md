# LanRemote for Windows x64 and x86

Open **About** to check the app version and architecture. Choose **Copy details** to copy both. Use the same architecture when updating.

See [setup](../README.md) and [building and testing](../docs/DEVELOPMENT.md). The graphical panel and tray run in the signed-in desktop session. The optional Windows service, firewall changes and virtual display installation may require administrator approval.

From the extracted folder, use PowerShell to run the console tool. These are independent examples.

```powershell
.\lanremote.com --help
.\lanremote.com start
.\lanremote.com status
.\lanremote.com url
.\lanremote.com lan port 7575
.\lanremote.com lan view-only on
.\lanremote.com autostart off
.\lanremote.com signout
.\lanremote.com stop
```

Use Security in the desktop panel to set a password without leaving it in shell history. The console program name is a Windows filename.
