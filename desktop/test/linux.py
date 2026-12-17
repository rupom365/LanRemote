"""Only run on an ephemeral CI display, never on a real desktop."""
import json
import os
import secrets
import sys
import time
from pathlib import Path
from threading import Thread

assert os.getenv("GITHUB_ACTIONS") == "true"
sys.path.insert(0, str(Path("build/AppDir/usr/lib/lanremote").resolve()))
from lanremote import Window, Gtk, GLib, keys, lib
from playwright.sync_api import sync_playwright

window = Window()
window.control.set_active(True)
window.audio.set_active(True)
secret = secrets.token_hex(16)
window.password.set_text(secret)
result = []

def test(url):
    try:
        with sync_playwright() as p:
            browser = p.chromium.launch(executable_path="/usr/bin/google-chrome", args=["--no-proxy-server"])
            page = browser.new_page()
            page.on("pageerror", lambda error: print(error))
            page.on("response", lambda r: print(r.status, r.url) if r.status>=400 else None)
            page.goto(url)
            page.fill("#password", secret)
            page.click("#authSubmit")
            page.wait_for_function("document.querySelector('video')?.videoWidth > 0")
            page.wait_for_function("document.querySelector('audio')?.srcObject?.getAudioTracks()[0]?.muted === false")
            print("Decoded X11 screen and received audio")
            browser.close()
            result.append(True)
    finally:
        GLib.idle_add(Gtk.main_quit)

def start():
    window.start()
    state = json.loads(lib.lr_state(keys))
    if not state.get("running"):
        print(window.notice.get_text(),flush=True)
        Gtk.main_quit()
        return False
    Thread(target=test, args=(state["url"],)).start()
    return False

GLib.idle_add(start)
Gtk.main()
window.stop()
assert result
