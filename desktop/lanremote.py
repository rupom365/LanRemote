"""Native GTK host controls. Network and media packets are handled by liblanremote."""
import ctypes as c
import json
import os
from pathlib import Path
import platform
import select
import subprocess
import sys
import gi

gi.require_version("Gtk", "3.0")
from gi.repository import Gtk, Gdk, GLib, Gio
from capture import Capture
from updates import Updates

root = Path(__file__).resolve().parent
lib = c.CDLL(str(root / "liblanremote.so"))
for fn in [lib.lr_version, lib.lr_addresses, lib.lr_state, lib.lr_next_input]:
    fn.restype = c.c_char_p
lib.lr_video.argtypes = [c.c_char_p, c.c_size_t, c.c_int, c.c_int, c.c_char_p, c.c_size_t, c.c_char_p, c.c_size_t]
lib.lr_audio.argtypes = [c.c_char_p, c.c_size_t]
config = Path(GLib.get_user_config_dir()) / "lanremote"
config.mkdir(mode=0o700, parents=True, exist_ok=True)
keys = os.fsencode(config / "trusted-v2")
wayland = os.environ.get("XDG_SESSION_TYPE") == "wayland" or bool(os.environ.get("WAYLAND_DISPLAY"))
# Route numbers match lr_network. The local network is on unless LAN.off exists; Mesh is off unless Mesh.on exists.
ROUTES = {"LAN": (1, "Local network", True), "Mesh": (2, "Cloudflare Mesh", False)}


def marker(name):
    return config / (name + (".off" if ROUTES[name][2] else ".on"))


def remember(name, active):
    """Saves a route choice for the next launch."""
    if active == ROUTES[name][2]:
        marker(name).unlink(missing_ok=True)
    else:
        marker(name).touch(exist_ok=True)


def label(text, style=""):
    item = Gtk.Label(label=text, xalign=0)
    item.set_line_wrap(True)
    if style:
        item.get_style_context().add_class(style)
    return item


def button(text, handler, style=""):
    b = Gtk.Button(label=text)
    b.connect("clicked", lambda _: handler())
    if style:
        b.get_style_context().add_class(style)
    return b


class Window(Gtk.Window):
    def __init__(self):
        super().__init__(title="LanRemote")
        self.set_default_size(560, 600)
        self.set_border_width(26)
        self.capture = self.helper = self.last = None
        self.monitors = []
        self.busy = self.sharing = self.strong = self.quiet = False
        box = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=14)
        self.add(box)
        title = Gtk.HeaderBar(title="LanRemote", show_close_button=True)
        self.updates = Updates(self, config, lib.lr_version().decode())
        title.pack_end(button("About", self.updates.about))
        self.set_titlebar(title)
        self.stack = Gtk.Stack()
        switch = Gtk.StackSwitcher(stack=self.stack, halign=Gtk.Align.CENTER)
        box.pack_start(switch, False, False, 0)
        box.pack_start(self.stack, True, True, 0)
        host = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=12)
        self.stack.add_titled(host, "host", "Share this desktop")
        self.host = host
        self.hint = label("", "dim-label")
        host.add(self.hint)
        # The route rows stay outside the form so a route can be switched off or on while sharing.
        self.routes = {}
        for name, (_, title, default) in ROUTES.items():
            row = Gtk.Box(orientation=Gtk.Orientation.HORIZONTAL, spacing=8)
            check = Gtk.CheckButton(label=title)
            check.set_size_request(150, -1)
            check.set_active(default != marker(name).exists())
            check.connect("toggled", self.route, name)
            menu = Gtk.ComboBoxText(hexpand=True)
            row.pack_start(check, False, False, 0)
            row.pack_start(menu, True, True, 0)
            host.add(row)
            self.routes[name] = (check, menu)
        self.form = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=10)
        host.add(self.form)
        self.monitor = Gtk.ComboBoxText()
        self.form.add(self.monitor)
        self.form.add(button("Refresh addresses and displays", self.refresh))
        self.password = Gtk.Entry(visibility=False)
        self.form.add(self.password)
        # Off by default: Mesh then takes paired devices only, even when the local network has a password.
        self.mesh_password = Gtk.CheckButton(label="Allow password sign-in on Mesh")
        self.mesh_password.set_active((config / "Mesh.password").exists())
        self.mesh_password.connect("toggled", lambda _: self.sync())
        self.form.add(self.mesh_password)
        self.transports = {}
        protocols = Gtk.Box(orientation=Gtk.Orientation.HORIZONTAL, spacing=8, homogeneous=True)
        for name in ("LAN", "Mesh"):
            menu = Gtk.ComboBoxText()
            for mode in ("HTTP", "HTTPS", "HTTPS (replace CA)"):
                menu.append_text(f"{name} · {mode}")
            menu.set_active(int((config / (name + ".https")).exists()))
            self.transports[name] = menu
            protocols.add(menu)
        self.form.add(protocols)
        self.control = Gtk.CheckButton(label="Allow mouse and keyboard")
        self.audio = Gtk.CheckButton(label="Share computer audio")
        self.form.add(self.control)
        if wayland:
            self.form.add(label("Wayland asks for desktop-wide control separately. Use trackpad mode."))
        self.form.add(self.audio)
        self.form.add(button("Start sharing", self.start, "suggested-action"))
        self.live = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=12)
        host.add(self.live)
        self.url = label("")
        self.url.set_selectable(True)
        self.live.add(self.url)
        self.ca = label("")
        self.ca.set_selectable(True)
        self.live.add(self.ca)
        self.export_ca = button("Show public CA certificate", lambda: Gtk.show_uri_on_window(
            self, (config / "trusted-v2-public").as_uri(), Gdk.CURRENT_TIME))
        self.live.add(self.export_ca)
        self.status = label("")
        self.live.add(self.status)
        self.live.add(button("Stop sharing", self.stop, "destructive-action"))
        self.pair = button("Pair device", lambda: self.command("pair"))
        self.live.add(self.pair)
        self.approve = button("Approve matching code", lambda: self.command("approve", self.last.get("code", "")))
        self.live.add(self.approve)
        self.cancel = button("Cancel pairing", lambda: self.command("cancel"))
        self.live.add(self.cancel)
        host.add(label("Trusted devices", "dim-label"))
        self.devices = Gtk.ComboBoxText()
        host.add(self.devices)
        self.forget = button("Revoke device", self.revoke)
        host.add(self.forget)
        client = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=14)
        self.stack.add_titled(client, "client", "Connect to a computer")
        client.add(label("Open the remote desktop in your default browser."))
        self.remote = Gtk.Entry(placeholder_text="192.168.1.24:7575")
        client.add(self.remote)
        client.add(button("Open viewer", self.view, "suggested-action"))
        self.notice = label("")
        box.add(self.notice)
        box.add(label(f"LanRemote   ·   {lib.lr_version().decode()}   ·   Linux {platform.machine()}", "dim-label"))
        self.connect("destroy", self.quit)
        self.show_all()
        self.refresh()
        self.poll()
        GLib.timeout_add(500, self.poll)
        GLib.timeout_add(10, self.events)
        for name in ("org.freedesktop.ScreenSaver", "org.gnome.ScreenSaver"):
            Gio.bus_get_sync(Gio.BusType.SESSION, None).signal_subscribe(
                name, name, "ActiveChanged", None, None, Gio.DBusSignalFlags.NONE,
                lambda *args: self.stop() if args[5].unpack()[0] else None)
        try:
            Gio.bus_get_sync(Gio.BusType.SYSTEM, None).signal_subscribe(
                "org.freedesktop.login1", "org.freedesktop.login1.Manager", "PrepareForSleep",
                None, None, Gio.DBusSignalFlags.NONE,
                lambda *args: self.stop() if args[5].unpack()[0] else None)
        except GLib.Error:
            pass

    def refresh(self):
        found = {name: [] for name in ROUTES}
        for a in json.loads(lib.lr_addresses()):
            found["Mesh" if a["mesh"] else "LAN"].append(a)
        for name, (_, menu) in self.routes.items():
            menu.remove_all()
            for a in found[name]:
                menu.append(a["ip"], a["ip"]+"   ·   "+a["name"])
            if not found[name]:
                menu.append_text("Not connected")
            menu.set_active(0)
        self.monitor.remove_all()
        self.monitors.clear()
        if wayland:
            self.monitors.append(None)
            self.monitor.append_text("Choose a screen in the system dialog")
        else:
            display = Gdk.Display.get_default()
            for i in range(display.get_n_monitors()):
                mon = display.get_monitor(i)
                g, k = mon.get_geometry(), mon.get_scale_factor()
                self.monitors.append((g.x*k, g.y*k, g.width*k, g.height*k))
                self.monitor.append_text(f"Display {i+1}   ·   {g.width*k} × {g.height*k}")
        self.monitor.set_active(0)
        self.sync()

    def chosen(self, name):
        """The route's address, or an empty string when it is unchecked or has no address."""
        check, menu = self.routes[name]
        return (check.get_active() and menu.get_active_id()) or ""

    def sync(self):
        # Routes stay locked while a Wayland screen picker is open, so what starts is what is shown.
        for check, menu in self.routes.values():
            ready = menu.get_active_id() is not None and not self.busy
            check.set_sensitive(ready)
            menu.set_sensitive(ready and not (self.sharing and check.get_active()))
        lan, mesh = self.chosen("LAN"), self.chosen("Mesh")
        mesh_password = self.mesh_password.get_active()
        self.password.set_placeholder_text("Password · 12 characters minimum" if lan or (mesh and mesh_password) else
                                           "No password needed · paired devices only" if mesh else "Password")
        self.hint.set_text("Use a trusted network. The password works on both networks." if lan and mesh and mesh_password else
                           "Use a trusted network. Mesh viewers need a paired device." if lan and mesh else
                           "Use a trusted network. Viewers need the password or a paired device." if lan else
                           "Viewers need the password or a paired device." if mesh and mesh_password else
                           "Only paired devices can connect over Mesh." if mesh else
                           "Turn on a network to share.")

    def route(self, check, name):
        """While sharing, a checkbox opens or closes its route at once."""
        if self.quiet:
            return
        if self.sharing:
            ip, transport = self.chosen(name), self.transports[name]
            if (check.get_active() and not ip) or not lib.lr_route(ROUTES[name][0], ip.encode(), transport.get_active()):
                self.quiet = True
                check.set_active(not check.get_active())
                self.quiet = False
                self.notice.set_text("Stop sharing and set a password of at least 12 characters to add the local network."
                                     if name == "LAN" and not self.strong else "Could not listen on that address. Check port 7575.")
            else:
                self.notice.set_text("")
                if ip and transport.get_active() == 2:
                    transport.set_active(1)
                remember(name, check.get_active())
        else:
            remember(name, check.get_active())
        self.sync()

    def view(self):
        scheme = "https" if self.remote.get_text().strip().startswith("https://") else "http"
        address = self.remote.get_text().strip().removeprefix(scheme + "://").rstrip("/")
        ip, _, port = address.partition(":")
        if not lib.lr_network(ip.encode()) or (port and not (port.isascii() and port.isdigit() and len(port)<=5 and 0<int(port)<65536)):
            return self.notice.set_text("Enter a private IPv4 address and optional port.")
        Gtk.show_uri_on_window(self, f"{scheme}://{ip}:{port or '7575'}", Gdk.CURRENT_TIME)

    def start(self):
        lan, mesh = self.chosen("LAN"), self.chosen("Mesh")
        secret = self.password.get_text()
        # The choice also covers a Mesh route switched on later while sharing.
        mesh_password = self.mesh_password.get_active()
        if not (lan or mesh) or self.monitor.get_active()<0:
            return self.notice.set_text("Turn on a network and select a display.")
        if (lan or secret or mesh_password) and len(secret)<12:
            return self.notice.set_text("Use at least 12 characters for password access.")
        self.notice.set_text("")
        self.form.set_sensitive(False)
        self.busy = True
        self.sync()
        try:
            for name, menu in self.transports.items():
                preference = config / (name + ".https")
                if menu.get_active() > 0:
                    preference.touch(exist_ok=True)
                else:
                    preference.unlink(missing_ok=True)
            if mesh_password:
                (config / "Mesh.password").touch(exist_ok=True)
            else:
                (config / "Mesh.password").unlink(missing_ok=True)
            self.capture = Capture(lib, self.stop)
            mon = self.monitors[self.monitor.get_active()]
            sound, control = self.audio.get_active(), self.control.get_active()
            w, h = self.capture.start(mon, sound)
            if control:
                args = ["portal.py", w, h] if wayland else ["x11.py", w, h, mon[0], mon[1]]
                self.helper = subprocess.Popen(["/usr/bin/python3", "-I", root/"helpers"/args[0],
                                                *map(str, args[1:])], stdin=subprocess.PIPE,
                                               stdout=subprocess.PIPE, bufsize=0)
                if wayland:
                    if not select.select([self.helper.stdout], [], [], 90)[0] or self.helper.stdout.readline()!=b"ready\n":
                        raise RuntimeError("Control permission unavailable. Retry in view-only mode.")
            lan_tls, mesh_tls = self.transports["LAN"].get_active(), self.transports["Mesh"].get_active()
            if not self.capture or not lib.lr_start(os.fsencode(root/"web"), lan.encode(), mesh.encode(), secret.encode(),
                                                    keys, w, h, control, sound, lan_tls, mesh_tls, mesh_password):
                raise RuntimeError("Could not listen on that address. Check port 7575.")
            for name, ip in (("LAN", lan), ("Mesh", mesh)):
                if ip and self.transports[name].get_active() == 2:
                    self.transports[name].set_active(1)
            self.strong = len(secret) >= 12
            self.password.set_text("")
        except Exception as exc:
            self.stop(str(exc))
        finally:
            self.busy = False
            self.form.set_sensitive(True)
            self.sync()
            self.poll()

    def stop(self, reason=""):
        if self.capture:
            cap, self.capture = self.capture, None
            cap.stop()
        if self.helper:
            self.helper.stdin.close()
            self.helper = None
        lib.lr_stop()
        self.notice.set_text(reason)
        self.last = None
        self.sharing = False
        self.sync()

    def quit(self, *_):
        self.stop()
        Gtk.main_quit()

    def events(self):
        if self.helper and self.helper.poll() is not None:
            self.stop("Input helper exited. Check permissions or use view only.")
        for _ in range(64):
            data = lib.lr_next_input()
            if not data:
                break
            if self.helper:
                try:
                    self.helper.stdin.write(data+b"\n")
                except BrokenPipeError:
                    self.stop("Desktop control ended.")
        return True

    def command(self, action, code=""):
        if not lib.lr_command(keys, action.encode(), code.encode()):
            self.notice.set_text("Request expired or trust settings could not be saved.")
        self.poll()

    def revoke(self):
        code = self.devices.get_active_text()
        if code:
            self.stop()
            self.command("forget", code)

    def poll(self):
        s = json.loads(lib.lr_state(keys))
        if s["lost"]:
            self.stop("Network address changed.")
            return True
        # One route lost its address: close it and keep sharing on the other.
        lost = [("Mesh" if r["route"] == "mesh" else "LAN") for r in s.get("routes", []) if r.get("lost")]
        for name in lost:
            lib.lr_route(ROUTES[name][0], b"", 0)
            self.quiet = True
            self.routes[name][0].set_active(False)
            self.quiet = False
            self.notice.set_text(f"Network address changed. Stopped sharing on {ROUTES[name][1]}.")
        if lost:
            s = json.loads(lib.lr_state(keys))
        if s == self.last:
            return True
        self.last = s
        self.form.set_visible(not s["running"])
        self.live.set_visible(s["running"])
        self.sharing = s["running"]
        self.sync()
        routes = s.get("routes", [])
        self.url.set_text("\n".join(r["url"] for r in routes))
        # Each route has its own certificate, so show one fingerprint per HTTPS route.
        hashes = [("Cloudflare Mesh" if r["route"] == "mesh" else "Local network") + " CA SHA-256\n" +
                  r["fingerprint"][:32] + "\n" + r["fingerprint"][32:] for r in routes if "fingerprint" in r]
        self.ca.set_visible(bool(hashes))
        self.export_ca.set_visible(bool(hashes))
        self.ca.set_text("\n".join(hashes))
        self.status.set_text("Connected from "+s["viewer"] if "viewer" in s else
                             "Compare with "+s["peer"]+"   ·   "+s["code"] if "code" in s else
                             "Choose Pair with PC within two minutes." if s["pairing"] else
                             "Turn on a network to accept viewers." if not routes else "Waiting for a viewer")
        self.pair.set_visible(not s["pairing"] and "viewer" not in s)
        self.cancel.set_visible(s["pairing"])
        self.approve.set_visible("code" in s)
        self.devices.remove_all()
        for code in s["devices"] or ["No paired devices"]:
            self.devices.append_text(code)
        self.devices.set_active(0)
        self.forget.set_sensitive(bool(s["devices"]))
        self.forget.set_label("Stop sharing and revoke" if s["running"] else "Revoke device")
        return True


if __name__ == "__main__":
    window = Window()
    Gtk.main()
