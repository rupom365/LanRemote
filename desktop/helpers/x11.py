"""Inject input on the selected X11 monitor using XTest."""
import ctypes as c
import json
import sys

x = c.CDLL('libX11.so.6')
xt = c.CDLL('libXtst.so.6')
x.XOpenDisplay.restype = c.c_void_p
display = c.c_void_p(x.XOpenDisplay(None))
if not display:
    sys.exit('No X display')
from pathlib import Path
sys.path.insert(0, str(Path(__file__).resolve().parent))
from keymap import keysym_name

held = set()
width, height, left, top = map(int, sys.argv[1:])
scroll = [0., 0.]

def emit(button, code, down):
    if not code:
        return
    action = xt.XTestFakeButtonEvent if button else xt.XTestFakeKeyEvent
    action(display, code, int(down), 0)
    if down:
        held.add((button, code))
    else:
        held.discard((button, code))

def key(name):
    name = keysym_name(name)
    return x.XKeysymToKeycode(display, x.XStringToKeysym(name.encode())) & 255

def reset():
    for button, code in list(held):
        emit(button, code, False)
    x.XFlush(display)

def process(e):
    if e.get('reset'):
        reset()
    if 'x' in e:
        xt.XTestFakeMotionEvent(display, -1, left+round(e['x']*(width-1)), top+round(e['y']*(height-1)), 0)
    if e.get('button', 3) < 3:
        emit(True, e['button']+1, e['down'])
    if 'key' in e:
        emit(False, key(e['key']), e['down'])
    if 'text' in e:
        for char in e['text']:
            sym = ord(char) if ord(char)<256 else 0x1000000+ord(char)
            code = x.XKeysymToKeycode(display, sym) & 255
            if not code:
                continue
            shift = x.XKeycodeToKeysym(display, code, 1)==sym
            if shift:
                emit(False, key('ShiftLeft'), True)
            emit(False, code, True)
            emit(False, code, False)
            if shift:
                emit(False, key('ShiftLeft'), False)
    for i, delta in enumerate(('dy','dx')):
        scroll[i] += max(-600, min(600, e.get(delta,0)))
        while abs(scroll[i]) >= 40:
            btn = 4 + 2*i + int(scroll[i]>0)
            emit(True, btn, True)
            emit(True, btn, False)
            scroll[i] += -40 if scroll[i]>0 else 40
    x.XFlush(display)

try:
    for line in sys.stdin:
        process(json.loads(line))
finally:
    reset()
