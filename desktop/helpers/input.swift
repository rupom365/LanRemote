import Foundation
import CoreGraphics

let display = CGDirectDisplayID(CommandLine.arguments[1]) ?? CGMainDisplayID()
let bounds = CGDisplayBounds(display)
var point = bounds.origin
var held = Set<CGKeyCode>()
var buttons = Set<Int>()
let names = "KeyA KeyS KeyD KeyF KeyH KeyG KeyZ KeyX KeyC KeyV IntlBackslash KeyB KeyQ KeyW KeyE KeyR KeyY KeyT Digit1 Digit2 Digit3 Digit4 Digit6 Digit5 Equal Digit9 Digit7 Minus Digit8 Digit0 BracketRight KeyO KeyU BracketLeft KeyI KeyP Enter KeyL KeyJ Quote KeyK Semicolon Backslash Comma Slash KeyN KeyM Period Tab Space Backquote Backspace _ Escape MetaRight MetaLeft ShiftLeft CapsLock AltLeft ControlLeft ShiftRight AltRight ControlRight".components(separatedBy:" ")
var codes: [String:CGKeyCode] = ["ArrowLeft":123,"ArrowRight":124,"ArrowDown":125,"ArrowUp":126,
    "Home":115,"End":119,"Delete":117,"PageUp":116,"PageDown":121]
for (i,name) in names.enumerated() where name != "_" { codes[name] = CGKeyCode(i) }
for (i,code) in [122,120,99,118,96,97,98,100,101,109,103,111].enumerated() { codes["F\(i+1)"] = CGKeyCode(code) }
func key(_ code:CGKeyCode, _ down:Bool) {
    if down { held.insert(code) } else { held.remove(code) }
    let e = CGEvent(keyboardEventSource:nil,virtualKey:code,keyDown:down)
    var flags:CGEventFlags = []
    if held.contains(55) || held.contains(54) { flags.insert(.maskCommand) }
    if held.contains(56) || held.contains(60) { flags.insert(.maskShift) }
    if held.contains(58) || held.contains(61) { flags.insert(.maskAlternate) }
    if held.contains(59) || held.contains(62) { flags.insert(.maskControl) }
    e?.flags = flags
    e?.post(tap:.cghidEventTap)
}
func mouse(_ button:Int,_ down:Bool?) {
    let types:[[CGEventType]] = [[.leftMouseUp,.leftMouseDown,.leftMouseDragged],
        [.otherMouseUp,.otherMouseDown,.otherMouseDragged],[.rightMouseUp,.rightMouseDown,.rightMouseDragged]]
    guard (0...2).contains(button) else {return}
    let kind:CGEventType
    if let down = down {
        kind = types[button][down ? 1:0]
        if down {buttons.insert(button)} else {buttons.remove(button)}
    } else {kind = buttons.isEmpty ? .mouseMoved : types[button][2]}
    let btn:[CGMouseButton] = [.left,.center,.right]
    CGEvent(mouseEventSource:nil,mouseType:kind,mouseCursorPosition:point,mouseButton:btn[button])?.post(tap:.cghidEventTap)
}
func reset() {
    for code in Array(held) { key(code,false) }
    for button in Array(buttons) { mouse(button,false) }
}
while let line = readLine() {
    guard let e = try? JSONSerialization.jsonObject(with:Data(line.utf8)) as? [String:Any] else { continue }
    if e["reset"] != nil { reset() }
    if let x = e["x"] as? Double, let y = e["y"] as? Double {
        point = CGPoint(x:bounds.minX+x*(bounds.width-1),y:bounds.minY+y*(bounds.height-1))
        mouse(buttons.first ?? 0,nil)
    }
    if let down = e["down"] as? Bool {
        if let button = e["button"] as? Int {mouse(button,down)}
        if let name = e["key"] as? String, let code = codes[name] {key(code,down)}
    }
    if let text = e["text"] as? String {
        for char in text {
            let units = Array(String(char).utf16)
            for down in [true,false] {
                let evt = CGEvent(keyboardEventSource:nil,virtualKey:0,keyDown:down)
                evt?.keyboardSetUnicodeString(stringLength:units.count,unicodeString:units)
                evt?.post(tap:.cghidEventTap)
            }
        }
    }
    if let dx = e["dx"] as? Double, let dy = e["dy"] as? Double {
        CGEvent(scrollWheelEvent2Source:nil,units:.pixel,wheelCount:2,
            wheel1:Int32(max(-600,min(600,-dy))),wheel2:Int32(max(-600,min(600,-dx))),wheel3:0)?.post(tap:.cghidEventTap)
    }
}
reset()
