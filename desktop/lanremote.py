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
        self.busy = False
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
        self.form = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=10)
        host.add(self.form)
        self.form.add(label("Use a trusted network. Leave the Mesh password blank for paired access only.", "dim-label"))
        self.address = Gtk.ComboBoxText()
        self.address.connect("changed", self.network)
        self.form.add(self.address)
        self.monitor = Gtk.ComboBoxText()
        self.form.add(self.monitor)
        self.form.add(button("Refresh addresses and displays", self.refresh))
        self.password = Gtk.Entry(visibility=False, placeholder_text="LAN password · 12 characters minimum")
        self.form.add(self.password)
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
        self.address.remove_all()
        for a in json.loads(lib.lr_addresses()):
            self.address.append(a["ip"], a["ip"]+"   ·   "+a["name"]+("   ·   Mesh" if a["mesh"] else ""))
        self.address.set_active(0)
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

    def network(self, *_):
        ip = self.address.get_active_id()
        self.password.set_placeholder_text("Optional Mesh password · blank for paired only" if ip and lib.lr_network(ip.encode()) == 2 else "LAN password · 12 characters minimum")

    def view(self):
        scheme = "https" if self.remote.get_text().strip().startswith("https://") else "http"
        address = self.remote.get_text().strip().removeprefix(scheme + "://").rstrip("/")
        ip, _, port = address.partition(":")
        if not lib.lr_network(ip.encode()) or (port and not (port.isascii() and port.isdigit() and len(port)<=5 and 0<int(port)<65536)):
            return self.notice.set_text("Enter a private IPv4 address and optional port.")
        Gtk.show_uri_on_window(self, f"{scheme}://{ip}:{port or '7575'}", Gdk.CURRENT_TIME)

    def start(self):
        ip = self.address.get_active_id()
        secret = self.password.get_text()
        if not ip or self.monitor.get_active()<0:
            return self.notice.set_text("Select a private address and a display.")
        if (lib.lr_network(ip.encode())==1 or secret) and len(secret)<12:
            return self.notice.set_text("Use at least 12 characters for password access.")
        self.notice.set_text("")
        self.form.set_sensitive(False)
        self.busy = True
        try:
            transport = self.transports["Mesh" if lib.lr_network(ip.encode()) == 2 else "LAN"]
            for name, menu in self.transports.items():
                preference = config / (name + ".https")
                if menu.get_active() > 0:
                    preference.touch(exist_ok=True)
                else:
                    preference.unlink(missing_ok=True)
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
            if not self.capture or not lib.lr_start(os.fsencode(root/"web"), ip.encode(), secret.encode(), keys, w, h, control, sound, transport.get_active()):
                raise RuntimeError("Could not listen on that address. Check port 7575.")
            if transport.get_active() == 2:
                transport.set_active(1)
            self.password.set_text("")
        except Exception as exc:
            self.stop(str(exc))
        finally:
            self.busy = False
            self.form.set_sensitive(True)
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
        if s == self.last:
            return True
        self.last = s
        self.form.set_visible(not s["running"])
        self.live.set_visible(s["running"])
        self.url.set_text(s.get("url",""))
        fingerprint = s.get("fingerprint", "")
        self.ca.set_visible(bool(fingerprint))
        self.export_ca.set_visible(bool(fingerprint))
        self.ca.set_text("CA SHA-256\n" + fingerprint[:32] + "\n" + fingerprint[32:])
        self.status.set_text("Connected from "+s["viewer"] if "viewer" in s else
                             "Compare with "+s["peer"]+"   ·   "+s["code"] if "code" in s else
                             "Choose Pair with PC within two minutes." if s["pairing"] else "Waiting for a viewer")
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
