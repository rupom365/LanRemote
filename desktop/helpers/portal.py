"""Wayland relative input via a user-approved XDG RemoteDesktop session."""
import ctypes
import json
import os
from pathlib import Path
import secrets
import sys
from gi.repository import Gio, GLib

sys.path.insert(0, str(Path(__file__).resolve().parent))
from keymap import keysym_name

service = 'org.freedesktop.portal.Desktop'
interface = 'org.freedesktop.portal.RemoteDesktop'
root = '/org/freedesktop/portal/desktop'
bus = Gio.bus_get_sync(Gio.BusType.SESSION, None)
variant = GLib.Variant
loop = GLib.MainLoop()
width, height = map(int, sys.argv[1:])
xkb = ctypes.CDLL('libxkbcommon.so.0')
xkb.xkb_keysym_from_name.restype = ctypes.c_uint32

def request(method, signature, *args, **options):
    token = 'lr' + secrets.token_hex(12)
    options['handle_token'] = variant('s', token)
    result = []
    sender = bus.get_unique_name()[1:].replace('.', '_')
    path = root + '/request/' + sender + '/' + token

    def response(_bus, _sender, _path, _iface, _name, parameters):
        result.extend(parameters.unpack())
        loop.quit()

    sub = bus.signal_subscribe(service, 'org.freedesktop.portal.Request', 'Response',
                               path, None, Gio.DBusSignalFlags.NONE, response)
    bus.call_sync(service, root, interface, method, variant(signature, (*args, options)),
                  None, Gio.DBusCallFlags.NONE, 10000, None)
    loop.run()
    bus.signal_unsubscribe(sub)
    if not result or result[0]:
        raise SystemExit('Desktop control permission denied')
    return result[1]

session = request('CreateSession', '(a{sv})',
                  session_handle_token=variant('s', 'lr'+secrets.token_hex(12)))['session_handle']
bus.signal_subscribe(service, 'org.freedesktop.portal.Session', 'Closed', session, None,
                     Gio.DBusSignalFlags.NONE, lambda *_: loop.quit())
request('SelectDevices', '(oa{sv})', session, types=variant('u', 3))
granted = request('Start', '(osa{sv})', session, '')
if granted.get('devices', 0) & 3 != 3:
    sys.exit('Desktop did not grant both input devices')

def send(method, signature, *args):
    bus.call(service, root, interface, 'Notify'+method,
             variant('(oa{sv}'+signature+')', (session, {}, *args)),
             None, Gio.DBusCallFlags.NONE, 2000, None, None)

held = set()
last = None

def press(method, code, down):
    if not code:
        return
    send(method, 'iu', code, int(down))
    if down:
        held.add((method, code))
    else:
        held.discard((method, code))

def reset():
    global last
    last = None
    for name, code in list(held):
        press(name, code, False)

def process(e):
    global last
    if e.get('reset'):
        reset()
    if 'x' in e:
        pos = (e['x']*width, e['y']*height)
        if last and pos != last:
            send('PointerMotion', 'dd', pos[0]-last[0], pos[1]-last[1])
        last = pos
    if e.get('button', 3) < 3:
        press('PointerButton', (272, 274, 273)[e['button']], e['down'])
    if 'key' in e:
        key = keysym_name(e['key'])
        if len(key)==1:
            key = key.lower()
        press('KeyboardKeysym', xkb.xkb_keysym_from_name(key.encode(), 0), e['down'])
    if 'text' in e:
        for char in e['text']:
            sym = xkb.xkb_utf32_to_keysym(ord(char))
            press('KeyboardKeysym', sym, True)
            press('KeyboardKeysym', sym, False)
    if 'dy' in e:
        send('PointerAxis', 'dd', e['dx'], e['dy'])

pending = b''
def read_input(fd, _condition):
    global pending
    data = os.read(fd, 65536)
    if not data:
        loop.quit()
        return False
    lines = (pending+data).split(b'\n')
    pending = lines.pop()
    for line in lines:
        process(json.loads(line))
    return True

GLib.io_add_watch(0, GLib.IO_IN | GLib.IO_HUP, read_input)
print('ready', flush=True)
try:
    loop.run()
finally:
    reset()
    bus.flush_sync(None)
