keys = dict(Enter='Return', Backspace='BackSpace', Space='space', Escape='Escape',
            ShiftLeft='Shift_L', ShiftRight='Shift_R', ControlLeft='Control_L',
            ControlRight='Control_R', AltLeft='Alt_L', AltRight='Alt_R',
            MetaLeft='Super_L', MetaRight='Super_R', PageUp='Prior', PageDown='Next',
            Minus='minus', Equal='equal', BracketLeft='bracketleft', BracketRight='bracketright',
            Semicolon='semicolon', Quote='apostrophe', Backquote='grave', Comma='comma',
            Period='period', Slash='slash', Backslash='backslash')

def keysym_name(name):
    return keys.get(name, name.removeprefix('Key').removeprefix('Digit').removeprefix('Arrow'))
