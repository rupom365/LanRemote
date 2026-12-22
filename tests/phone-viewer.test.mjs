import test from 'node:test'
import assert from 'node:assert/strict'
import { createHash, createHmac, pbkdf2Sync, randomBytes, webcrypto } from 'node:crypto'
import { readFileSync } from 'node:fs'
import vm from 'node:vm'

const asset = name => readFileSync(new URL('../android/app/src/main/assets/phone/' + name, import.meta.url), 'utf8')
const html = asset('index.html'), css = asset('app.css'), source = asset('app.js')
const sha = data => createHash('sha256').update(data).digest()
const hmac = (key, data) => createHmac('sha256', key).update(data).digest()
const settle = () => new Promise(r => setImmediate(() => setImmediate(r)))

/** The phone's side of the sign-in, independent of the page. */
class Phone {
  password = 'correct horse'; salt = randomBytes(16); secret = randomBytes(32); known = ['computer1']; viewer = null; iterations = 120000
  log = []; liar = false
  reply(path, body) {
    this.log.push([path, body])
    if (path === '/api/hello') return [200, { service: 'lanremote', name: 'Redmi Note 13', passwordSet: true }]
    if (path === '/api/login') {
      if (body.device && !this.known.includes(body.device)) return [401, { code: 'forgotten', error: 'Enter the password to connect.' }]
      this.open = { ...body, server: randomBytes(16).toString('hex') }
      return [200, { nonce: this.open.server, salt: body.device ? '' : this.salt.toString('hex'), iterations: body.device ? 0 : this.iterations }]
    }
    const { nonce, device, server } = this.open
    const root = device ? this.secret : pbkdf2Sync(this.password, this.salt, this.iterations, 32, 'sha256')
    const message = ['LanRemote-phone-v1', nonce, server, sha(body.sdp).toString('hex')].join('\n')
    const stored = sha(hmac(root, 'Client Key')), mask = hmac(stored, message), given = Buffer.from(body.proof, 'hex')
    if (!sha(given.map((b, i) => b ^ mask[i])).equals(stored)) return [401, { code: 'password', error: 'Incorrect password.' }]
    if (this.viewer && !body.takeover && body.tab !== this.tab) return [409, { code: 'busy', viewer: this.viewer }]
    this.tab = body.tab
    const key = hmac(this.liar ? randomBytes(32) : root, 'Server Key')
    return [200, { sdp: 'answer', proof: hmac(key, message + '\n' + sha('answer').toString('hex')).toString('hex') }]
  }
}

async function open({ phone = new Phone(), device, webview, hash = '', paused, opener, agent = 'Mozilla/5.0 (Windows NT 10.0) Chrome/140.0' } = {}) {
  const timers = new Map(), listeners = {}, sent = [], ids = {}
  let timer = 0
  class Element {
    style = { setProperty() {} }; dataset = {}; attributes = {}; on = {}; hidden = false; textContent = ''; value = ''; offsetWidth = 400; offsetHeight = 800
    classList = { add() {}, remove() {} }
    toggleAttribute(n, on) { on ? this.attributes[n] = '' : delete this.attributes[n] }
    hasAttribute(n) { return n in this.attributes }
    setAttribute(n, v) { this.attributes[n] = String(v) }
    getAttribute(n) { return this.attributes[n] ?? null }
    addEventListener(n, f) { this.on[n] = f }
    querySelector() { return new Element() } querySelectorAll() { return [] }
    contains() { return false }
    getBoundingClientRect() { return { left: 100, top: 50, width: 200, height: 400, right: 300, bottom: 450 } }
    animate() {} closest() { return null } select() { this.selected = true } setPointerCapture() {}
    focus() { document.activeElement = this; this.onfocus?.() }
    blur() { document.activeElement = document.body; this.onblur?.() }
    click() { if (!this.disabled) this.onclick?.({ currentTarget: this, preventDefault() {} }) }
    play() { return Promise.resolve() }
  }
  for (const [, id] of html.matchAll(/ id="([\w-]+)"/g)) ids[id] = new Element()
  ids.remember.checked = true
  const document = { fullscreenEnabled: false, body: new Element(), documentElement: new Element(), activeElement: null, visibilityState: 'visible', fullscreenElement: null,
    getElementById: id => ids[id] ?? assert.fail('No element #' + id), querySelectorAll: () => [], addEventListener: (n, f) => { (listeners['document-' + n] ??= []).push(f) }, createElement: () => new Element() }
  document.activeElement = document.body
  const storage = initial => { const m = new Map(Object.entries(initial)); return { getItem: k => m.get(k) ?? null, setItem: (k, v) => m.set(k, String(v)), removeItem: k => m.delete(k), m } }
  const local = storage(device ? { 'lanremote-device': JSON.stringify({ id: 'computer1', secret: phone.secret.toString('hex') }) } : {})
  const links = []
  class Link {
    connectionState = 'new'; constructor() { links.push(this) }
    addTransceiver() { return { setCodecPreferences: c => { this.codecs = c.map(x => x.mimeType) } } }
    createDataChannel() { return this.channel = { readyState: 'open', send: m => sent.push(m) } }
    async createOffer() { return { type: 'offer', sdp: 'offer' + links.length + '\r\na=rtpmap:111 opus/48000/2\r\na=fmtp:111 minptime=10;useinbandfec=1\r\n' } }
    async setLocalDescription(d) { this.localDescription = d }
    async setRemoteDescription(d) { this.remote = d.sdp }
    async getStats() { return new Map() }
    close() { this.closed = true }
  }
  const window = { opener, addEventListener: (n, f) => { listeners['window-' + n] = f }, ...webview && { chrome: { webview: { postMessage: m => webview.push(m), addEventListener: (n, f) => { listeners['webview-' + n] = f } } } } }
  const context = { window, document, performance, TextEncoder, crypto: webcrypto, localStorage: local, sessionStorage: storage(paused ? { 'lanremote-paused': '1' } : {}),
    location: { hash, pathname: '/', host: '10.0.0.5:7575', protocol: 'http:', reload() {} }, navigator: { userAgent: agent, platform: 'Win32' },
    setTimeout: (f, ms = 0) => { if (!ms) { setImmediate(f); return 0 } timers.set(++timer, { f, ms }); return timer }, clearTimeout: id => timers.delete(id), setInterval: () => 0, clearInterval() {},
    requestAnimationFrame: f => f(), matchMedia: q => ({ matches: q.includes('hover') }), addEventListener: (n, f) => { listeners[n] = f }, innerWidth: 1440, innerHeight: 900, screen: { availWidth: 1920, availHeight: 1040 },
    AbortSignal: {}, MediaStream: class { active = true }, RTCPeerConnection: Link, RTCRtpReceiver: { getCapabilities: () => ({ codecs: [{ mimeType: 'video/VP8' }, { mimeType: 'video/H264' }] }) },
    fetch: async (path, o) => { if (phone.down) throw Error('network'); const [status, body] = phone.reply(path, o.body && JSON.parse(o.body)); return { ok: status === 200, json: async () => body } } }
  context.globalThis = context
  vm.runInNewContext(source, context)
  const view = () => document.body.dataset.view
  const until = async want => { for (let i = 0; i < 4000 && view() !== want; i++) await settle(); assert.equal(view(), want, ids['signin-error'].textContent) }
  const link = () => links.at(-1)
  const status = more => link().channel.onmessage({ data: JSON.stringify({ name: 'Redmi Note 13', control: true, typing: true, direct: true, dark: false, screen: 'on', locked: false, consent: false, encode: 9, ...more }) })
  const picture = (w = 864, h = 1920) => { Object.assign(ids.picture, { videoWidth: w, videoHeight: h, readyState: 4, srcObject: { active: true }, paused: false }); ids.picture.onresize(); ids.picture.onloadeddata() }
  const api = { phone, ids, document, window, local, links, link, sent, view, until, status, picture, listeners,
    take: () => sent.splice(0).filter(m => !/^[po] /.test(m)), asked: () => sent.splice(0).filter(m => m.startsWith('o ')),
    fire: ms => { for (const [id, t] of [...timers]) if (t.ms === ms) { timers.delete(id); t.f() } },
    submit: () => ids.signin.onsubmit({ preventDefault() {} }),
    key: (key, more = {}) => { const e = { key, code: '', preventDefault() { this.defaultPrevented = true }, ...more }; listeners.keydown(e); if (document.activeElement === ids['keys-in']) ids['keys-in'].onkeydown(e); return e },
    // Coordinates are fractions of the picture.
    mouse: (x, y, more) => ({ clientX: 100 + x * 200, clientY: 50 + y * 400, pointerId: 1, pointerType: 'mouse', button: 0, preventDefault() {}, ...more }),
    async live(more) { for (let i = 0; i < 4000 && !link()?.remote; i++) await settle(); link().channel.onopen(); status(more); picture(); assert.equal(view(), 'live'); api.take() } }
  return api
}

test('the page loads nothing from elsewhere and fits its own security policy', () => {
  assert.doesNotMatch(html + css + source, /https?:\/\/(?!www\.w3\.org)/)
  assert.doesNotMatch(html, / style=| on\w+=|<script>/)
  for (const [, id] of source.matchAll(/\$\('([\w-]+)'\)/g)) assert.match(html, new RegExp(` id="${id}"`), id)
  for (const [, id] of html.matchAll(/href="#([\w-]+)"/g)) assert.match(html, new RegExp(`<symbol id="${id}"`), id)
})

test('signs in without sending the password, asks for H.264 and never buffers', async () => {
  const v = await open(); await v.until('signin')
  assert.equal(v.document.activeElement, v.ids.password)
  v.submit(); assert.match(v.ids['signin-error'].textContent, /Enter the password/)
  v.ids.password.value = 'correct horse'; v.submit()
  for (let i = 0; i < 4000 && !v.link()?.remote; i++) await settle()
  assert.equal(v.link().remote, 'answer')
  assert.equal(v.ids.password.value, '')
  assert.doesNotMatch(JSON.stringify(v.phone.log), /correct horse/)
  assert.deepEqual([...v.link().codecs], ['video/H264', 'video/VP8'])
  const receiver = { playoutDelayHint: null, jitterBufferTarget: null }
  v.link().ontrack({ receiver, track: {} })
  assert.deepEqual(receiver, { playoutDelayHint: 0, jitterBufferTarget: 0 })
  v.link().channel.onopen()
  assert.deepEqual(v.take(), ['name Chrome on Windows', 'hello', 'audio computer', 'remember'])
  v.status(); v.picture()
  assert.equal(v.view(), 'live')
  v.link().channel.onmessage({ data: JSON.stringify({ device: 'computer1', secret: 'ab'.repeat(32) }) })
  assert.deepEqual(JSON.parse(v.local.getItem('lanremote-device')), { id: 'computer1', secret: 'ab'.repeat(32) })
})

test('refuses a wrong password, a phone that does not know it, and weak requests', async () => {
  const v = await open(); await v.until('signin')
  v.ids.password.value = 'wrong'; v.submit(); await v.until('connecting'); await v.until('signin')
  assert.equal(v.ids['signin-error'].textContent, 'Incorrect password.')
  assert.ok(v.ids.password.selected)
  v.phone.liar = true
  v.ids.password.value = 'correct horse'; v.submit(); await v.until('connecting'); await v.until('signin')
  assert.match(v.ids['signin-error'].textContent, /not your phone/)
  assert.ok(v.links.every(l => !l.remote), 'never connects to an unproven phone')
  v.phone.iterations = 1
  const before = v.phone.log.length
  v.submit(); await v.until('connecting'); await v.until('signin')
  assert.equal(v.phone.log.length, before + 1, 'no proof is sent for a weak request')
})

test('a remembered computer connects by itself, unless it was disconnected or forgotten', async () => {
  const v = await open({ device: true }); await v.live()
  assert.ok(!v.phone.log.some(([, b]) => b?.device === undefined && b?.proof === undefined && b), 'no password sign-in')
  v.ids.disconnect.click()
  assert.equal(v.view(), 'signin')
  assert.ok(v.document.body.hasAttribute('data-known'), 'one click connects again')
  assert.ok(v.sent.includes('stop'))
  const waiting = await open({ device: true, paused: true }); await waiting.until('signin')
  assert.equal(waiting.links.length, 0)
  const phone = new Phone(); phone.known = []
  const gone = await open({ phone, device: true }); await gone.until('signin')
  assert.equal(gone.local.getItem('lanremote-device'), null)
  assert.match(gone.ids['signin-error'].textContent, /Enter the password/)
})

test('asks before taking over, and never takes over silently', async () => {
  const phone = new Phone(); phone.viewer = 'Edge on Windows'
  const v = await open({ phone, device: true }); await v.until('busy')
  assert.equal(v.ids['busy-title'].textContent, 'In use by Edge on Windows')
  assert.ok(v.phone.log.filter(([p]) => p === '/api/connect').every(([, b]) => !b.takeover))
  v.ids['take-over'].click(); await v.live()
  v.link().channel.onmessage({ data: 'end Another computer took over.' })
  assert.equal(v.view(), 'signin')
  v.fire(200); await settle()
  assert.equal(v.view(), 'signin', 'the two computers must not fight')
})

test('replaces only its own session, also from its separate window', async () => {
  const v = await open({ device: true }); await v.live()
  v.phone.viewer = 'Chrome on Windows' // the phone has not noticed yet that this tab is gone
  v.link().connectionState = 'failed'; v.link().onconnectionstatechange(); v.fire(200); await v.live()
  v.phone.tab = 'somebody else'; v.phone.viewer = 'Edge on Windows'
  v.link().connectionState = 'failed'; v.link().onconnectionstatechange(); v.fire(200); await v.until('busy')
  assert.ok(v.phone.log.every(([, b]) => !b?.takeover))
  const first = await open({ device: true }); await first.live()
  first.ids['own-window'].click.call(Object.assign(first.ids['own-window'], { disabled: true }))
  const tab = first.phone.tab; first.phone.viewer = 'Chrome on Windows'
  const second = await open({ phone: first.phone, device: true, hash: '#window', opener: { handoff: { typedKey: null, tab } } }); await second.live()
  assert.ok(second.ids['own-window'].hidden)
})

test('inside the Android app the picture fills the screen and Back goes to the other phone', async () => {
  const v = await open({ device: true, agent: 'Mozilla/5.0 (Linux; Android 16) Chrome/140.0 LanRemoteAndroid/3.4.0' }); const out = [], port = { postMessage: m => out.push(m) }
  v.listeners['window-message']({ data: 'LanRemoteControls', ports: [port] })
  port.onmessage({ data: 'back' }); assert.deepEqual(out.splice(0), ['back-ok', 'close'], 'nothing to go back in yet')
  await v.live()
  assert.ok(v.document.body.hasAttribute('data-full') && v.ids['own-window'].hidden && !v.ids.screenshot.disabled)
  assert.ok(out.splice(0).includes('orient portrait'))
  v.ids.full.click(); assert.ok(v.document.body.hasAttribute('data-full'), 'there is nothing else to show')
  port.onmessage({ data: 'back' }); assert.deepEqual(v.take(), ['back']); assert.deepEqual(out.splice(0), ['back-ok'])
  v.picture(1920, 864); assert.deepEqual(out.splice(0), ['orient landscape'])
  // A tap with a finger on a text field of the phone brings up this phone's keyboard.
  const p = v.ids.picture; v.take(); v.asked(); out.length = 0
  p.onpointerdown(v.mouse(.3, .4, { pointerId: 7, pointerType: 'touch' })); p.onpointerup(v.mouse(.3, .4, { pointerId: 7, pointerType: 'touch', type: 'pointerup' }))
  assert.deepEqual(v.asked(), ['o 0.30000 0.40000'], 'asks what the tap landed on')
  v.link().channel.onmessage({ data: 'o text 0.1 0.35 0.9 0.45' }); assert.ok(out.includes('show-ime'), 'opens the keyboard')
  out.length = 0; p.onpointerdown(v.mouse(.3, .4, { pointerId: 8, pointerType: 'touch' })); p.onpointerup(v.mouse(.3, .4, { pointerId: 8, pointerType: 'touch', type: 'pointerup' }))
  v.asked(); v.link().channel.onmessage({ data: 'o click 0.1 0.35 0.9 0.45' }); assert.ok(!out.includes('show-ime'), 'not for a button')
  v.ids.disconnect.click(); assert.ok(out.includes('orient free') && out.includes('close') && v.sent.includes('stop'))
})

test('inside the desktop app the window follows the phone and the frame moves it', async () => {
  const out = [], v = await open({ device: true, hash: '#app,top', webview: out }); await v.live()
  assert.ok(v.document.body.hasAttribute('data-app') && !v.document.body.hasAttribute('data-full') && v.ids['own-window'].hidden)
  assert.equal(out[0], 'ready'); assert.ok(out.includes('ar 0.45'))
  const body = v.document.body
  assert.ok(!body.hasAttribute('data-strip') && !v.ids.side.hidden, 'the strip waits for its key')
  v.ids['strip-key'].click(); assert.ok(body.hasAttribute('data-strip')); assert.equal(v.ids['strip-key'].getAttribute('aria-pressed'), 'true')
  assert.equal(v.local.m.get('lanremote-strip'), '1', 'and stays as it was left')
  v.ids['strip-key'].click(); assert.ok(!body.hasAttribute('data-strip')); assert.equal(v.local.m.get('lanremote-strip'), '0')
  assert.ok(!v.ids['shot-key'].disabled, 'the screenshot key works while the picture is live')
  assert.equal(v.ids.pin.getAttribute('aria-pressed'), 'true'); assert.equal(v.ids['pin-bar'].getAttribute('aria-pressed'), 'true')
  out.length = 0; v.ids['pin-bar'].click(); assert.deepEqual(out, ['top 0']); assert.equal(v.ids.pin.getAttribute('aria-pressed'), 'false')
  v.listeners['webview-message']({ data: 'top 1' }); assert.equal(v.ids['pin-bar'].getAttribute('aria-pressed'), 'true', 'the window says what it did')
  out.length = 0; v.picture(1920, 864); assert.equal(out[0], 'ar ' + 1920 / 864)
  const press = (selector, button = 0) => { out.length = 0; for (const f of v.listeners['document-mousedown']) f({ button, preventDefault() {}, target: { closest: s => s.split(', ').includes(selector) } }); return out }
  // Device 100..300 x 50..450, screen 110..290 x 60..440: its frame resizes, the strip and the margin above it move.
  v.ids.screen.getBoundingClientRect = () => ({ left: 110, top: 60, right: 290, bottom: 440, width: 180, height: 380 })
  const at = (x, y, inBar, inScreen) => { out.length = 0; for (const f of v.listeners['document-mousedown']) f({ button: 0, clientX: x, clientY: y, target: { closest: s => inBar && s === '#bar' || inScreen && s === '#screen' || null } }); return out }
  assert.deepEqual(at(104, 250), ['drag']); assert.deepEqual(at(296, 250), ['drag']); assert.deepEqual(at(200, 446), ['drag'], 'the frame moves the phone')
  assert.deepEqual(at(105, 55), ['size tl']); assert.deepEqual(at(298, 448), ['size br']); assert.deepEqual(at(296, 60), ['size tr']); assert.deepEqual(at(104, 446), ['size bl'])
  assert.deepEqual(at(200, 30), ['drag'], 'above the phone'); assert.deepEqual(at(104, 30, true), ['drag'], 'the strip only moves')
  assert.deepEqual(at(200, 250, false, true), [], 'the picture is for touching')
  assert.deepEqual(press('#device'), ['drag']); assert.deepEqual(press('#screen'), [], 'the picture is for touching'); assert.deepEqual(press('button'), []); assert.deepEqual(press('#device', 2), [])
  v.ids.pin.click(); v.ids.minimize.click(); v.ids.close.click(); assert.deepEqual(out, ['top 0', 'minimize', 'close']); assert.equal(v.ids['pin-bar'].getAttribute('aria-pressed'), 'false'); assert.ok(v.sent.includes('stop'))
  const plain = await open({ device: true, hash: '#app' }); assert.ok(!plain.document.body.hasAttribute('data-app'), 'an ordinary browser gets the ordinary page')
})

test('the phone\'s sound: where it plays is chosen here and kept', async () => {
  const v = await open({ device: true }); await v.live()
  assert.ok(v.ids['menu-sound'].hidden, 'no sound without direct control')
  v.status({ sound: 'computer', sounds: ['computer', 'both', 'phone'] })
  assert.ok(!v.ids['menu-sound'].hidden); assert.equal(v.ids['sound-now'].textContent, 'Only on this computer')
  const track = { kind: 'audio' }, before = v.ids.picture.srcObject
  v.link().ontrack({ receiver: {}, track }); assert.equal(v.ids.picture.srcObject, before, 'sound never replaces the picture')
  v.ids['menu-sound'].click(); assert.equal(v.document.body.dataset.panel, 'sound')
  assert.match(v.link().localDescription.sdp, /a=fmtp:111 minptime=10;useinbandfec=1;stereo=1;sprop-stereo=1\r\n/, 'stereo is asked for')
  v.status({ sound: 'both', sounds: ['computer', 'both', 'phone'] }); assert.equal(v.ids['sound-now'].textContent, 'On the phone and this computer')
})

test('reconnects by itself after a drop and gives up on request', async () => {
  const v = await open({ device: true }); await v.live()
  const first = v.link()
  first.connectionState = 'disconnected'; first.onconnectionstatechange()
  first.connectionState = 'connected'; first.onconnectionstatechange(); v.fire(3000)
  assert.equal(v.view(), 'live', 'a short dropout recovers')
  first.connectionState = 'failed'; first.onconnectionstatechange()
  assert.equal(v.view(), 'lost'); assert.ok(first.closed)
  v.phone.down = true; v.fire(200); await settle(); await settle(); await settle()
  assert.equal(v.view(), 'lost')
  v.phone.down = false; v.fire(2000); await v.live()
  v.link().connectionState = 'failed'; v.link().onconnectionstatechange(); v.ids['give-up'].click()
  assert.equal(v.view(), 'signin')
})

test('shows what the phone is doing and disables what cannot work', async () => {
  const v = await open({ device: true }); await v.live()
  v.status({ screen: 'off' })
  assert.equal(v.view(), 'off'); assert.ok(v.ids.home.disabled && !v.ids.power.disabled)
  v.ids.power.click(); v.ids.wake.click()
  assert.deepEqual(v.take(), ['wake', 'wake'])
  v.status(); assert.equal(v.view(), 'live'); v.ids.power.click(); assert.deepEqual(v.take(), ['sleep'])
  v.status({ control: false, typing: false })
  assert.ok(v.document.body.hasAttribute('data-view-only') && v.ids.home.disabled && !v.ids.screenshot.disabled)
  v.ids.home.click(); v.key('Escape'); v.ids.picture.onpointerdown(v.mouse(.5, .5)); v.ids.picture.on.wheel(v.mouse(.5, .5, { deltaX: 0, deltaY: 100, deltaMode: 0 }))
  assert.deepEqual(v.take(), [], 'view only sends nothing')
  v.picture(1920, 864); assert.equal(v.document.body.dataset.orient, 'landscape')
  const waiting = await open({ device: true })
  for (let i = 0; i < 4000 && !waiting.link()?.remote; i++) await settle()
  waiting.link().channel.onopen(); waiting.status({ consent: true, direct: false }); assert.equal(waiting.view(), 'consent')
  waiting.take(); waiting.ids.ask.click(); assert.deepEqual(waiting.take(), ['ask'])
  waiting.status({ direct: false }); waiting.picture(); assert.equal(waiting.view(), 'live'); assert.ok(waiting.ids.dark.hidden)
  waiting.status({ consent: true, direct: false }); assert.equal(waiting.view(), 'consent', 'casting was stopped on the phone')
  waiting.status({ consent: true, direct: false, screen: 'off' }); assert.equal(waiting.view(), 'off', 'wake it first')
})

test('streams touch while the pointer is still down', async () => {
  const v = await open({ device: true }); await v.live(); const p = v.ids.picture
  p.onpointermove(v.mouse(.1, .1))
  p.onpointerdown(v.mouse(.25, .5)); assert.deepEqual(v.take(), ['d 0 0.25000 0.50000'])
  p.onpointermove(v.mouse(.5, 1.4)); assert.deepEqual(v.take(), ['m 0 0.50000 1.00000'], 'stays inside the screen')
  p.onpointerdown(v.mouse(.75, .5, { pointerId: 2, pointerType: 'touch' }))
  p.onpointerup(v.mouse(.5, .5)); p.onlostpointercapture(v.mouse(.5, .5))
  assert.deepEqual(v.take(), ['d 1 0.75000 0.50000', 'u 0 0.50000 0.50000'])
  v.window.onblur(); assert.deepEqual(v.take(), ['c'])
  p.oncontextmenu(v.mouse(.5, .5)); assert.deepEqual(v.take(), [], 'a long press on a touch screen must not go back')
  p.onpointerdown(v.mouse(.5, .5, { button: 2 })); p.onpointerdown(v.mouse(.5, .5, { button: 1 }))
  assert.deepEqual(v.take(), ['back', 'home'])
})

test('the cursor shows what is under it and follows a drag', async () => {
  const v = await open({ device: true }); await v.live(); const p = v.ids.picture, cursor = () => p.style.cursor
  const wait = () => new Promise(r => setTimeout(r, 60)), ask = async () => { await wait(); for (const ms of [...Array(51).keys()]) v.fire(ms); await settle(); return v.asked() }
  assert.equal(cursor(), 'default')
  p.onpointermove(v.mouse(.5, .5)); assert.deepEqual(await ask(), ['o 0.50000 0.50000'])
  v.link().channel.onmessage({ data: 'o click 0.4 0.4 0.6 0.6' }); assert.equal(cursor(), 'pointer')
  p.onpointermove(v.mouse(.55, .5)); assert.equal(cursor(), 'pointer'); assert.deepEqual(await ask(), [], 'still the same item')
  v.fire(180); assert.equal((await ask()).length, 1, 'asks once more when the mouse rests')
  p.onpointermove(v.mouse(.9, .5)); assert.equal(cursor(), 'default', 'left it'); assert.equal((await ask()).length, 1)
  v.link().channel.onmessage({ data: 'o text 0.8 0.4 1 0.6' }); assert.equal(cursor(), 'text')
  v.link().channel.onmessage({ data: 'o slide 0.8 0.4 1 0.6' }); assert.equal(cursor(), 'grab')
  p.onpointerdown(v.mouse(.9, .5)); assert.equal(cursor(), 'grab')
  p.onpointermove(v.mouse(.91, .5)); assert.equal(cursor(), 'grab', 'a click may wobble'); p.onpointermove(v.mouse(.7, .5)); assert.equal(cursor(), 'grabbing')
  p.onpointerup(v.mouse(.7, .5)); assert.notEqual(cursor(), 'grabbing')
  v.link().channel.onmessage({ data: 'o' }); assert.equal(cursor(), 'default', 'nothing to click here')
  p.onpointerdown(v.mouse(.9, .5)); p.onpointermove(v.mouse(.5, .5)); assert.equal(cursor(), 'grabbing')
  v.status({ control: false }); assert.equal(cursor(), 'default', 'a drag that control ended')
  v.status({}); p.onpointermove(v.mouse(.2, .2)); assert.notEqual(cursor(), 'grabbing'); await ask()
  v.status({ control: false }); p.onpointermove(v.mouse(.2, .2)); assert.deepEqual(await ask(), [], 'view only never asks'); assert.equal(cursor(), 'default')
})

test('wheel drags one finger and Ctrl pinches with two', async () => {
  const v = await open({ device: true }); await v.live()
  const wheel = more => v.ids.picture.on.wheel(v.mouse(.5, .5, { deltaX: 0, deltaY: 40, deltaMode: 0, ...more }))
  wheel(); wheel()
  assert.deepEqual(v.take(), ['d 8 0.50000 0.50000', 'm 8 0.50000 0.40000', 'm 8 0.50000 0.30000'])
  v.fire(120); assert.deepEqual(v.take(), ['u 8 0.50000 0.30000'])
  wheel({ deltaY: 2 }); wheel({ deltaY: 2 }); v.fire(120)
  assert.deepEqual(v.take(), [], 'a tiny movement is not a tap')
  wheel({ ctrlKey: true, deltaY: -100 })
  assert.deepEqual(v.take(), ['d 8 0.50000 0.39000', 'd 9 0.50000 0.61000', 'm 8 0.50000 0.33590', 'm 9 0.50000 0.66410'])
  v.fire(120); v.take()
  for (let i = 0; i < 3; i++) wheel({ ctrlKey: true, deltaY: 100 })
  const out = v.take()
  assert.deepEqual(out.slice(0, 2), ['d 8 0.50000 0.22000', 'd 9 0.50000 0.78000'], 'zooming out starts wide')
  assert.deepEqual(out.slice(-2), ['u 8 0.50000 0.40000', 'u 9 0.50000 0.60000'], 'and lifts at the limit')
  wheel(); v.take(); v.ids.picture.onpointerdown(v.mouse(.5, .5))
  assert.deepEqual(v.take().map(m => m.slice(0, 3)), ['u 8', 'd 0'], 'a click ends the scroll first')
})

test('types text, special keys and shortcuts', async () => {
  const v = await open({ device: true }); await v.live(); const box = v.ids['keys-in']
  v.key('Tab'); v.key('Shift'); assert.notEqual(v.document.activeElement, box, 'the keyboard can still reach the buttons')
  v.key('x'); assert.equal(v.document.activeElement, box, 'typing needs no extra click')
  box.value = '😀'.repeat(1001); box.oninput({})
  assert.deepEqual(v.take(), ['t ' + '😀'.repeat(1000), 't 😀'])
  box.value = 'に'; box.oninput({ isComposing: true }); assert.deepEqual(v.take(), [], 'waits for the input method'); box.value = ''
  v.key('Enter', { shiftKey: true }); v.key('a', { ctrlKey: true }); v.key('Escape'); v.key('x')
  assert.deepEqual(v.take(), ['k Enter 1', 'k selectAll 0', 'back'])
  v.key('с', { ctrlKey: true, code: 'KeyC' }); v.key('Z', { metaKey: true, shiftKey: true })
  assert.deepEqual(v.take(), ['k copy 0', 'k redo 0'])
  v.key('h', { altKey: true }); v.key('ArrowUp', { altKey: true }); v.key('ArrowLeft', { altKey: true })
  assert.deepEqual(v.take(), ['home', 'vol+', 'back'])
  v.key('€', { altKey: true, ctrlKey: true, code: 'KeyE' }); assert.deepEqual(v.take(), [], 'AltGr types a character')
  v.ids.more.click(); v.key('Escape'); assert.deepEqual(v.take(), [], 'Escape closes a panel first')
})

test('sends each composed syllable once and before the key that follows', async () => {
  const v = await open({ device: true }); await v.live(); const box = v.ids['keys-in']; box.focus()
  box.on.compositionstart(); box.value = '가'; box.oninput({ isComposing: true })
  box.on.compositionend(); box.on.compositionstart(); box.value = '가나'; box.oninput({ isComposing: true }); await settle()
  assert.deepEqual(v.take(), ['t 가'])
  assert.equal(box.value, '가나', 'an unfinished syllable is left alone')
  box.on.compositionend(); v.key('Enter', { keyCode: 229 }); assert.deepEqual(v.take(), ['t 나'])
  v.key('Enter', { keyCode: 13 }); await settle()
  assert.deepEqual(v.take(), ['k Enter 0']); assert.equal(box.value, '')
})
