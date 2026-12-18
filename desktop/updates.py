"""User-initiated package downloads, with periodic release checks on the GTK main screen."""
import hashlib
import json
import os
from pathlib import Path
import re
import tempfile
import threading
import time
import urllib.request

REPO = "https://github.com/rupom365/LanRemote"
API = "https://api.github.com/repos/rupom365/LanRemote/releases/latest"
DAY = 86400


def parse_version(value):
    if not re.fullmatch(r"[0-9]{1,6}\.[0-9]{1,6}\.[0-9]{1,6}", value):
        raise ValueError("Unexpected release version")
    return tuple(map(int, value.split(".")))


def request(url, limit):
    req = urllib.request.Request(url, headers={"User-Agent": "LanRemote-Updater"})
    with urllib.request.urlopen(req, timeout=20) as response:
        if not response.geturl().startswith("https://"):
            raise ValueError("Unexpected redirect")
        data = response.read(limit + 1)
        if len(data) > limit:
            raise ValueError("Download too large")
        return data


def release(data, current, package):
    if data["prerelease"] or data["draft"] or not data["tag_name"].startswith("v"):
        raise ValueError("Not a stable release")
    version = data["tag_name"][1:]
    if parse_version(version) <= parse_version(current):
        return None
    files = {a["name"]: a for a in data["assets"] if a["state"] == "uploaded"}
    name = f"LanRemote-{version}-linux-{package}"
    digest = files[name]["digest"]
    if "SHA256SUMS.txt" not in files or not re.fullmatch("sha256:[a-f0-9]{64}", digest):
        raise ValueError("Incomplete release")
    return version, name, digest[7:]


def download(info, folder):
    version, name, digest = info
    data = request(f"{REPO}/releases/download/v{version}/{name}", 32*1024*1024)
    if hashlib.sha256(data).hexdigest() != digest:
        raise ValueError("Checksum mismatch")
    target = Path(tempfile.mkdtemp(prefix="LanRemote-", dir=folder))/name
    target.write_bytes(data)
    return target


class Updates:
    def __init__(self, window, config, version):
        from gi.repository import GLib, Gtk
        self.glib, self.gtk = GLib, Gtk
        self.window, self.version = window, version
        self.settings = config/"updates.json"
        self.busy = False
        self.package = ("x86_64.AppImage" if os.environ.get("APPIMAGE") or os.environ.get("APPDIR")
                        else "amd64.deb" if Path("/etc/debian_version").exists() else "x86_64.rpm")
        GLib.timeout_add_seconds(5, self.poll)
        GLib.timeout_add_seconds(3600, self.hourly)

    def hourly(self):
        self.poll()
        return True

    def poll(self):
        if self.window.get_visible() and not self.window.capture and not self.window.busy:
            self.check(False)
        return False

    def dialog(self, title, description, buttons):
        dialog = self.gtk.MessageDialog(transient_for=self.window, modal=True, text=title)
        dialog.format_secondary_text(description)
        for i, name in enumerate(buttons):
            dialog.add_button(name, i+1)
        answer = dialog.run()
        dialog.destroy()
        return answer

    def about(self):
        answer = self.dialog("LanRemote "+self.version+" · Linux x64",
            REPO+"\n\nBased on TailRemote by Lewis Orton and contributors · AGPL-3.0\n\n"
            "Checks GitHub daily while idle.",
            ["Close", "GitHub", "Check for updates"])
        if answer == 2:
            self.gtk.show_uri_on_window(self.window, REPO, 0)
        if answer == 3:
            self.check(True)

    def read(self):
        try:
            value = json.loads(self.settings.read_text())
            if isinstance(value, dict) and all(isinstance(value.get(k,0),(float,int)) for k in ("last","until")):
                return value
        except (ValueError, OSError):
            pass
        return {}

    def save(self, prefs):
        try:
            self.settings.write_text(json.dumps(prefs))
        except OSError:
            self.window.notice.set_text("Could not save reminder settings.")

    def run(self, task, complete, manual):
        self.busy = True
        def finish(ok, result):
            self.busy = False
            if ok:
                complete(result)
            elif manual:
                self.window.notice.set_text("GitHub check or verification failed. Please try again.")
            return False

        def worker():
            try:
                result = task()
            except Exception:
                self.glib.idle_add(finish, False, None)
            else:
                self.glib.idle_add(finish, True, result)
        threading.Thread(target=worker, daemon=True).start()

    def check(self, manual):
        prefs = self.read()
        if self.busy or (not manual and 0 <= time.time()-prefs.get("last",0) < DAY):
            return
        if manual:
            self.window.notice.set_text("Checking GitHub…")
        def complete(info):
            if not manual and (self.window.capture or self.window.busy):
                return
            now = time.time()
            prefs["last"] = now
            self.save(prefs)
            if manual:
                self.window.notice.set_text("" if info else "LanRemote is up to date.")
            if not info or (not manual and prefs.get("ignored")==info[0] and 0<prefs.get("until",0)-now<=7*DAY):
                return
            answer = self.dialog("LanRemote "+info[0]+" is available",
                "Download "+info[1]+" from GitHub?\nIgnore pauses this version for 7 days.",
                ["Ignore", "Download"])
            if answer == 1:
                self.save(dict(prefs, ignored=info[0], until=time.time()+7*DAY))
            if answer == 2:
                self.window.notice.set_text("Downloading and verifying…")
                folder = self.glib.get_user_special_dir(self.glib.UserDirectory.DIRECTORY_DOWNLOAD) or str(Path.home())
                self.run(lambda: download(info, folder), self.ready, True)
        self.run(lambda: release(json.loads(request(API, 2*1024*1024)),self.version,self.package), complete, manual)

    def ready(self, target):
        self.window.notice.set_text("Update saved in "+str(target.parent))
        if self.dialog("Update verified", "Stop sharing and quit LanRemote before installing the downloaded package. "
                       "For AppImage, allow execution on the new file and replace your previous copy.",
                       ["Close", "Show folder"]) == 2:
            self.gtk.show_uri_on_window(self.window, target.parent.as_uri(), 0)
