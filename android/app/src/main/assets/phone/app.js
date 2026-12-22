'use strict'
const $ = id => document.getElementById(id)
const body = document.body, video = $('picture'), keys = $('keys-in')
const flag = (name, on) => body.toggleAttribute('data-' + name, !!on)
const view = () => body.dataset.view
const popup = location.hash === '#window', inApp = /LanRemoteAndroid/.test(navigator.userAgent)
// Inside the desktop app the window itself is the phone. It handles moving, sizing and closing.
const desktop = location.hash.startsWith('#app') ? window.chrome?.webview : undefined
const edge = popup || inApp // the picture always fills the window
let mobile // message port to the Android app

// ---- Sign-in ------------------------------------------------------------------------------
// SCRAM (RFC 5802) with SHA-256. The page is served over HTTP, where browsers disable their own
// crypto API, so this brings a small SHA-256. The password itself never leaves this computer.

const K = new Uint32Array(64), START = new Uint32Array(8)
for (let n = 2, i = 0; i < 64; n++) {
  let prime = true
  for (let f = 2; f * f <= n; f++) if (n % f === 0) { prime = false; break }
  if (!prime) continue
  if (i < 8) START[i] = (Math.sqrt(n) % 1) * 2 ** 32
  K[i++] = (Math.cbrt(n) % 1) * 2 ** 32
}
const W = new Uint32Array(64)
function block(s) {
  for (let i = 16; i < 64; i++) {
    const a = W[i - 15], b = W[i - 2]
    W[i] = W[i - 16] + W[i - 7] + ((a >>> 7 | a << 25) ^ (a >>> 18 | a << 14) ^ a >>> 3) + ((b >>> 17 | b << 15) ^ (b >>> 19 | b << 13) ^ b >>> 10)
  }
  let [a, b, c, d, e, f, g, h] = s
  for (let i = 0; i < 64; i++) {
    const t = h + ((e >>> 6 | e << 26) ^ (e >>> 11 | e << 21) ^ (e >>> 25 | e << 7)) + (e & f ^ ~e & g) + K[i] + W[i] | 0
    const u = ((a >>> 2 | a << 30) ^ (a >>> 13 | a << 19) ^ (a >>> 22 | a << 10)) + (a & b ^ a & c ^ b & c) | 0
    h = g; g = f; f = e; e = d + t | 0; d = c; c = b; b = a; a = t + u | 0
  }
  s[0] += a; s[1] += b; s[2] += c; s[3] += d; s[4] += e; s[5] += f; s[6] += g; s[7] += h
}
function sha(data, state = START, before = 0) {
  const s = state.slice(), size = data.length + 9 + 63 & ~63, all = new Uint8Array(size), view = new DataView(all.buffer)
  all.set(data); all[data.length] = 128
  view.setUint32(size - 8, (data.length + before) / 2 ** 29); view.setUint32(size - 4, (data.length + before) * 8)
  for (let at = 0; at < size; at += 64) { for (let i = 0; i < 16; i++) W[i] = view.getUint32(at + i * 4); block(s) }
  const out = new Uint8Array(32), o = new DataView(out.buffer)
  s.forEach((v, i) => o.setUint32(i * 4, v))
  return out
}
const utf8 = text => new TextEncoder().encode(text)
const hex = data => Array.from(data, b => b.toString(16).padStart(2, '0')).join('')
const bytes = text => Uint8Array.from(text.match(/../g) || [], b => parseInt(b, 16))
const random = n => crypto.getRandomValues(new Uint8Array(n))
/** The hash states after the padded key. Repeated HMACs with one key then cost two blocks instead of four. */
function keyed(key) {
  if (key.length > 64) key = sha(key)
  return [0x36, 0x5c].map(pad => {
    const s = START.slice()
    for (let i = 0; i < 16; i++) { W[i] = 0; for (let j = 0; j < 4; j++) W[i] = W[i] << 8 | (key[i * 4 + j] || 0) ^ pad }
    block(s)
    return s
  })
}
const hmac = (key, data) => { const [inner, outer] = keyed(key); return sha(sha(typeof data === 'string' ? utf8(data) : data, inner, 64), outer, 64) }
async function stretch(password, salt, iterations) {
  const key = utf8(password), [inner, outer] = keyed(key)
  const first = hmac(key, new Uint8Array([...salt, 0, 0, 0, 1])), u = new Uint32Array(8), total = new Uint32Array(8), s = new Uint32Array(8)
  const words = new DataView(first.buffer)
  for (let i = 0; i < 8; i++) total[i] = u[i] = words.getUint32(i * 4)
  const half = state => {
    W.set(u); W[8] = 0x80000000; W.fill(0, 9, 15); W[15] = 768
    s.set(state); block(s); u.set(s)
  }
  let pause = performance.now()
  for (let n = 1; n < iterations; n++) {
    half(inner); half(outer)
    for (let i = 0; i < 8; i++) total[i] ^= u[i]
    // Let the page breathe, so the spinner keeps turning on slow devices.
    if (n % 2000 === 0 && performance.now() - pause > 12) { await new Promise(r => setTimeout(r)); pause = performance.now() }
  }
  const out = new Uint8Array(32), o = new DataView(out.buffer)
  total.forEach((v, i) => o.setUint32(i * 4, v))
  return out
}

class Refused extends Error { constructor(message, code, viewer) { super(message); this.code = code; this.viewer = viewer } }
async function post(path, data) {
  let response
  try {
    response = await fetch(path, { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(data),
      cache: 'no-store', credentials: 'omit', redirect: 'error', signal: AbortSignal.timeout?.(12000) })
  } catch { throw new Refused('The phone is not answering. Check that hosting is on and both are on the same network.', 'offline') }
  const reply = await response.json().catch(() => ({}))
  if (!response.ok) throw new Refused(reply.error || 'The phone refused the request.', reply.code || 'failed', reply.viewer)
  return reply
}

// A remembered computer has its own key. Without "Stay signed in" the stretched password stays in this tab only.
const STORE = 'lanremote-device'
// The phone lets a tab replace only its own session. Its separate window counts as the same tab.
let device = null, typedKey = null, tab = hex(random(16))
try { device = JSON.parse(localStorage.getItem(STORE)) } catch { /* storage is blocked */ }
try { if (popup && window.opener?.handoff) ({ typedKey, tab } = window.opener.handoff) } catch { /* another origin */ }
const keep = value => { device = value; try { value ? localStorage.setItem(STORE, JSON.stringify(value)) : localStorage.removeItem(STORE) } catch { /* storage is blocked */ } }

async function prove(sdp, password) {
  const nonce = hex(random(16))
  const challenge = await post('/api/login', { nonce, ...device && !password && { device: device.id } })
  let root
  if (device && !password) root = bytes(device.secret)
  else {
    // Never let a fake phone ask for a weak proof that would be easy to guess the password from.
    if (challenge.iterations < 100000 || challenge.iterations > 2000000) throw new Refused('The phone sent an unexpected sign-in request.', 'failed')
    if (password || typedKey?.salt !== challenge.salt) {
      if (!password) throw new Refused('Enter the password to connect.', 'password-changed')
      typedKey = { salt: challenge.salt, root: await stretch(password, bytes(challenge.salt), challenge.iterations) }
    }
    root = typedKey.root
  }
  const message = ['LanRemote-phone-v1', nonce, challenge.nonce, hex(sha(utf8(sdp)))].join('\n')
  const key = hmac(root, 'Client Key'), mask = hmac(sha(key), message)
  return { nonce: challenge.nonce, proof: hex(key.map((b, i) => b ^ mask[i])),
    expected: answer => hex(hmac(hmac(root, 'Server Key'), message + '\n' + hex(sha(utf8(answer))))) }
}

// ---- Connection ---------------------------------------------------------------------------

let name = 'Phone', peer, channel, state = {}, attempt = 0, retry, lost, shown = false
const send = message => { if (channel?.readyState === 'open') channel.send(message) }

function hangUp() {
  attempt++
  soundOut.srcObject = null
  clearTimeout(retry); clearTimeout(lost); clearTimeout(probe); clearInterval(meter)
  pressed = undefined
  if (pointers.size) { pointers.clear(); send('c') }
  scrollEnd()
  if (channel) channel.onclose = channel.onmessage = null
  if (peer) { peer.onconnectionstatechange = peer.ontrack = null; peer.close() }
  peer = channel = undefined
}
/** Back to the lock screen, with an optional reason. */
function leave(message = '', quiet = false) {
  send('stop')
  // The message needs a moment to go out before the connection closes.
  const old = peer
  peer = undefined
  hangUp()
  setTimeout(() => old?.close(), 80)
  shown = false
  video.srcObject = null
  closePanel()
  if (document.fullscreenElement) document.exitFullscreen()
  if (!edge) flag('full')
  flag('known', device || typedKey)
  show('signin')
  fail(quiet ? '' : message)
  $('signin-note').hidden = !quiet
  $('signin-note').textContent = quiet ? message : ''
  if (!body.hasAttribute('data-known') && matchMedia('(hover: hover)').matches) $('password').focus()
}
function fail(text) {
  $('signin-error').textContent = text
  $('password').setAttribute('aria-invalid', !!text)
}

async function connect({ password, takeover = false, again = false } = {}) {
  hangUp()
  const mine = attempt, current = () => mine === attempt
  if (!again) { shown = false; show('connecting') }
  try {
    const link = new RTCPeerConnection({ iceServers: [] })
    peer = link
    const media = link.addTransceiver('video', { direction: 'recvonly' })
    link.addTransceiver('audio', { direction: 'recvonly' })
    const codecs = globalThis.RTCRtpReceiver?.getCapabilities?.('video')?.codecs
    if (codecs?.some(c => /h264/i.test(c.mimeType))) media.setCodecPreferences?.([...codecs].sort((a, b) => /h264/i.test(b.mimeType) - /h264/i.test(a.mimeType)))
    const line = channel = link.createDataChannel('input')
    line.onopen = () => {
      send('name ' + describe()); send('hello'); send('audio ' + soundChoice)
      if ($('remember').checked && !device && password) send('remember')
      ping()
    }
    line.onmessage = e => current() && receive(e.data)
    line.onclose = () => current() && reconnect()
    link.ontrack = e => {
      if (e.track.kind === 'audio') return hear(e.track)
      // Show every frame the moment it is decoded instead of buffering for smoothness.
      if ('playoutDelayHint' in e.receiver) e.receiver.playoutDelayHint = 0
      if ('jitterBufferTarget' in e.receiver) e.receiver.jitterBufferTarget = 0
      video.srcObject = new MediaStream([e.track])
      video.play().catch(() => {})
    }
    link.onconnectionstatechange = () => {
      if (!current()) return
      clearTimeout(lost)
      if (link.connectionState === 'failed') reconnect()
      // Wi-Fi roaming and short dropouts recover on their own.
      else if (link.connectionState === 'disconnected') lost = setTimeout(reconnect, 3000)
      else if (link.connectionState === 'connected') send('hello')
    }
    // Opus in stereo, as the phone sends it. Without this the browser mixes the sound down to one channel.
    const offer = await link.createOffer(), opus = /a=rtpmap:(\d+) opus\/48000/i.exec(offer.sdp ?? '')?.[1]
    const stereo = opus && offer.sdp.replace(new RegExp(`(a=fmtp:${opus} [^\r\n]*)`), '$1;stereo=1;sprop-stereo=1')
    try { await link.setLocalDescription(stereo ? { type: 'offer', sdp: stereo } : offer) } catch { await link.setLocalDescription(offer) }
    const sdp = link.localDescription.sdp, login = await prove(sdp, password)
    if (!current()) return
    const answer = await post('/api/connect', { nonce: login.nonce, proof: login.proof, sdp, tab, takeover })
    if (!current()) return
    if (login.expected(answer.sdp) !== answer.proof) throw new Refused('This is not your phone: it does not know the password.', 'failed')
    $('password').value = ''
    await link.setRemoteDescription({ type: 'answer', sdp: answer.sdp })
    if (!current()) return
    meter = setInterval(measure, 1000)
    lost = setTimeout(() => link.connectionState !== 'connected' && reconnect(), 12000)
  } catch (e) {
    if (!current()) return
    const code = e instanceof Refused ? e.code : 'failed'
    if (code === 'busy') {
      hangUp()
      closePanel()
      $('busy-title').textContent = 'In use by ' + (e.viewer || 'another computer')
      pending = { password }
      return show('busy')
    }
    if (code === 'forgotten') keep(null)
    if (['password', 'password-changed', 'password-not-set'].includes(code)) typedKey = null
    if (again && ['offline', 'failed', 'expired', 'limited'].includes(code)) return reconnect()
    leave(code === 'forgotten' && !again ? 'Enter the password to connect.' : e instanceof Refused ? e.message : 'This browser could not connect. It must support WebRTC and H.264 video.')
    if (code === 'password') $('password').select()
  }
}
let pending = {}, tries = 0
function reconnect() {
  if (!shown && view() !== 'consent') return leave('Connection lost. Please try again.')
  hangUp()
  closePanel()
  show('lost')
  retry = setTimeout(() => connect({ again: true }), tries++ ? Math.min(1000 * tries, 5000) : 200)
}

function describe() {
  const ua = navigator.userAgent
  const browser = /Edg\//.test(ua) ? 'Edge' : /OPR\//.test(ua) ? 'Opera' : /Firefox\//.test(ua) ? 'Firefox' : /Chrome\//.test(ua) ? 'Chrome' : /Safari\//.test(ua) ? 'Safari' : 'Browser'
  const system = /Android/.test(ua) ? 'Android' : /iPhone|iPad/.test(ua) ? 'iPhone or iPad' : /Windows/.test(ua) ? 'Windows' : /Mac/.test(ua) ? 'Mac' : /CrOS/.test(ua) ? 'ChromeOS' : 'Linux'
  return (inApp || desktop ? 'LanRemote' : browser) + ' on ' + system
}

function receive(text) {
  if (text[0] === 'p') return pong(text)
  if (text[0] === 'o') return seen(text)
  if (text.startsWith('end')) {
    const reason = text.slice(4)
    if (reason === 'The computer went away.') return reconnect()
    const own = handedOver
    handedOver = false
    return leave(reason === 'Another computer took over.' && own ? 'Open in its own window.' : reason, true)
  }
  const message = JSON.parse(text)
  if (message.secret) { keep({ id: message.device, secret: message.secret }); $('forget').hidden = false; return }
  state = message
  if (state.encode !== null) encode = state.encode
  if (state.name !== name) rename(state.name)
  const control = state.control === true
  if (!control) { pointers.clear(); pressed = undefined }
  flag('view-only', !control)
  shape()
  $('mode').hidden = control
  $('forget').hidden = !device
  $('dark').hidden = !(state.direct && control)
  sounds()
  $('dark').setAttribute('aria-pressed', state.dark === true)
  $('stat-link').textContent = location.protocol === 'https:' ? 'HTTPS page, encrypted video' : 'Encrypted video'
  $('stat-engine').textContent = !control ? 'View only' : state.direct ? 'Direct' : 'Screen casting'
  settle()
}
/** Chooses what the glass shows from what the phone reports and whether a picture has arrived. */
function settle() {
  if (!channel || ['signin', 'busy'].includes(view())) return
  if (state.screen === 'off') return show('off') // also before a question, which nobody can answer on a dark phone
  if (state.consent) return show('consent')
  if (video.videoWidth && video.readyState >= 2) {
    shown = true; tries = 0; show('live')
  }
}
video.onloadeddata = video.onplaying = settle
video.onresize = () => { turn(); settle() }

// ---- Views --------------------------------------------------------------------------------

function rename(to) {
  name = to
  $('phone-name').textContent = $('signin-name').textContent = $('username').value = name
  $('connecting-text').textContent = 'Connecting to ' + name
  title()
}
const title = () => { document.title = { live: name, off: name, lost: 'Reconnecting – ' + name }[view()] || name + ' – LanRemote' }
const controls = ['notifications', 'type', 'back', 'home', 'recent', 'volume-up', 'volume-down', 'power']
function show(next) {
  const changed = view() !== next
  body.dataset.view = next
  const active = next === 'live' && state.control === true
  for (const id of controls) $(id).disabled = !(active || id === 'power' && next === 'off' && state.control === true)
  $('type').disabled = !active || state.typing !== true
  $('screenshot').disabled = $('shot-key').disabled = next !== 'live'
  $('own-window').hidden = edge || !!desktop
  if (!changed) return
  if (next !== 'live') { $('quality').dataset.level = 0; $('delay').textContent = { off: 'Screen off', lost: 'Reconnecting', consent: 'Waiting' }[next] || '' }
  if (['signin', 'busy', 'connecting'].includes(next)) { body.dataset.orient = 'portrait'; body.style.setProperty('--ar', .45); desktop?.postMessage('ar 0.45'); mobile?.postMessage('orient free') } else turn(false)
  title()
  arrange()
  shape()
}
/** Follows the picture's shape, and turns the whole phone when it changes between upright and sideways. */
function turn(animate = true) {
  if (!video.videoWidth || ['signin', 'busy', 'connecting'].includes(view())) return
  const orient = video.videoWidth > video.videoHeight ? 'landscape' : 'portrait', frame = $('device')
  const before = body.dataset.orient, long = Math.max(frame.offsetWidth, frame.offsetHeight)
  body.dataset.orient = orient
  body.style.setProperty('--ar', video.videoWidth / video.videoHeight)
  $('stat-size').textContent = video.videoWidth + ' × ' + video.videoHeight
  arrange()
  desktop?.postMessage('ar ' + video.videoWidth / video.videoHeight)
  mobile?.postMessage('orient ' + orient)
  if (!animate || desktop || edge || before === orient || matchMedia('(prefers-reduced-motion: reduce)').matches) return
  const scale = long / Math.max(frame.offsetWidth, frame.offsetHeight), from = orient === 'landscape' ? 90 : -90
  // Stay small until past the corner, so the phone never leaves the window.
  frame.animate([{ transform: `rotate(${from}deg) scale(${Math.min(scale, 1)})`, easing: 'ease-in' },
    { transform: `rotate(${from / 2}deg) scale(${Math.min(scale, 1) * .8})`, easing: 'ease-out' }, { transform: 'none' }], 380)
  for (const id of ['dock', 'tools', 'keys']) $(id).animate([{ opacity: 0 }, { opacity: 0, offset: .7 }, { opacity: 1 }], 520)
}
/** Facts about the space that CSS cannot see. */
function arrange() {
  const r = $('screen').getBoundingClientRect()
  const wide = body.dataset.orient === 'landscape'
  flag('compact', wide && r.width < 900)
  flag('narrow', wide && r.width < 470)
  // Where full screen has spare black for the controls: beside the picture, below it, or nowhere.
  body.dataset.room = (innerWidth - r.width) / 2 >= 76 && innerHeight >= 320 ? 'side' : innerHeight - r.bottom >= 76 && innerWidth >= 580 ? 'under' : 'none'
}
addEventListener('resize', arrange)

let opener_
function openPanel(which, from) {
  const next = body.dataset.panel === which ? '' : which
  if (!next) return closePanel()
  body.classList.add('moving'); setTimeout(() => { body.classList.remove('moving'); arrange() }, 280)
  if (from) opener_ = from
  body.dataset.panel = next
  expanded(); arrange()
  // Only for the keyboard: a click must not take it away from the phone.
  if (![body, video, keys].includes(document.activeElement)) [...$(next).querySelectorAll('button')].find(b => b.offsetParent && !b.disabled)?.focus({ preventScroll: true })
}
function closePanel() {
  if (!body.dataset.panel) return
  body.classList.add('moving'); setTimeout(() => { body.classList.remove('moving'); arrange() }, 280)
  const inside = $(body.dataset.panel).contains(document.activeElement)
  delete body.dataset.panel
  expanded(); arrange()
  if (inside) opener_?.focus({ preventScroll: true })
}
const expanded = () => { $('more').setAttribute('aria-expanded', body.dataset.panel === 'menu'); $('status').setAttribute('aria-expanded', body.dataset.panel === 'details') }
let toastTimer
function toast(text) { $('toast').textContent = text; $('toast').hidden = false; clearTimeout(toastTimer); toastTimer = setTimeout(() => { $('toast').hidden = true }, 2600) }

// Full screen: the controls rest while the pointer works on the picture.
let rest
const wakeControls = () => { clearTimeout(rest); flag('idle'); rest = setTimeout(() => body.hasAttribute('data-full') && flag('idle', true), 2500) }
function fill(on) {
  flag('full', on)
  const leaves = edge ? !!document.fullscreenElement : on, label = leaves ? 'Exit full screen' : 'Full screen'
  $('full').toggleAttribute('data-on', leaves)
  $('full').setAttribute('aria-label', label); $('full').title = label + ' (Alt+Enter)'
  closePanel(); arrange()
  if (on) body.dataset.room === 'none' ? flag('idle', true) : wakeControls(); else flag('idle')
}
function toggleFull() {
  if (desktop || inApp) return
  if (document.fullscreenElement) document.exitFullscreen()
  else if (!popup && body.hasAttribute('data-full')) fill(false)
  else if (document.fullscreenEnabled) document.documentElement.requestFullscreen().catch(() => fill(true))
  else fill(true) // iPhone
}
document.addEventListener('fullscreenchange', () => fill(edge || !!document.fullscreenElement))
video.addEventListener('pointerleave', e => { if (e.pointerType === 'mouse' && body.hasAttribute('data-full') && body.dataset.room !== 'none') wakeControls() })

// ---- Delay --------------------------------------------------------------------------------
// Probes measure the round trip and keep the phone's Wi-Fi radio awake while you use it.

let probe, meter, count = 0, trip = 0, encode = null, active = 0, before, delay = 0
const sentAt = new Map()
function ping() {
  if (!channel) return
  if (sentAt.size > 40) sentAt.clear()
  sentAt.set(++count, performance.now()); send('p ' + count)
  probe = setTimeout(ping, document.visibilityState === 'visible' && performance.now() - active < 5000 ? 50 : 500)
}
function pong(text) {
  const at = sentAt.get(+text.slice(2))
  if (at === undefined) return
  sentAt.delete(+text.slice(2))
  const ms = performance.now() - at
  trip = trip ? trip * .8 + ms * .2 : ms
}
async function measure() {
  if (!peer || view() !== 'live') return
  for (const s of (await peer.getStats()).values()) {
    if (s.type !== 'inbound-rtp' || s.kind !== 'video') continue
    const last = before
    before = s
    if (!last || last.id !== s.id || view() !== 'live') return
    const frames = s.framesDecoded - last.framesDecoded, time = s.timestamp - last.timestamp
    const decoded = s.jitterBufferEmittedCount - last.jitterBufferEmittedCount
    if (frames > 0 && encode !== null) {
      const wait = decoded > 0 ? (s.jitterBufferDelay - last.jitterBufferDelay) / decoded * 1000 : 0
      delay = encode + trip / 2 + wait + (s.totalDecodeTime - last.totalDecodeTime) / frames * 1000
    }
    // On a still screen there is no frame to time. The round trip still says how good the link is.
    const ms = Math.max(1, Math.round(delay || trip / 2)), level = ms <= 60 ? 3 : ms <= 150 ? 2 : 1
    $('delay').textContent = $('stat-delay').textContent = ms + ' ms'
    $('quality').dataset.level = level
    $('status').setAttribute('aria-label', name + ', connection ' + ['', 'poor', 'fair', 'good'][level] + ', ' + ms + ' ms')
    $('stat-fps').textContent = frames > 0 ? Math.round(frames * 1000 / time) + ' fps' : 'Still'
    $('stat-rate').textContent = ((s.bytesReceived - last.bytesReceived) * 8 / time / 1000).toFixed(1) + ' Mbps'
  }
}

// ---- Cursor -------------------------------------------------------------------------------
// The phone tells what is under the mouse, so the cursor shows what a click would do. While a button is held
// it shows the drag instead.

let spot, box, asked = 0, askTimer, pressed
function shape() {
  const kind = box && spot && spot[0] >= box[1] && spot[0] <= box[3] && spot[1] >= box[2] && spot[1] <= box[4] ? box[0] : ''
  video.style.cursor = !usable() ? 'default' : pressed?.moved ? 'grabbing' : { text: 'text', click: 'pointer', slide: 'grab' }[kind] || 'default'
  return kind
}
/** Asks again when the mouse is outside the known item, or when what is there may have changed. */
function look(changed) {
  if (!spot || pressed || !usable() || !state.direct || askTimer) return
  if (shape() && !changed && performance.now() - asked < 1000) return
  askTimer = setTimeout(() => {
    askTimer = 0
    if (!spot || pressed || !usable()) return
    asked = performance.now()
    send('o ' + clamp(spot[0]).toFixed(5) + ' ' + clamp(spot[1]).toFixed(5))
  }, Math.max(0, 50 - (performance.now() - asked)))
}
function seen(text) {
  const [, kind, ...edges] = text.split(' ')
  box = kind && [kind, ...edges.map(Number)]
  shape()
  // A tap on a text field brings up this device's keyboard, as with a computer.
  if (tapped && performance.now() - tapped < 1500) { tapped = 0; if (kind === 'text') typeHere() }
}
let tapped = 0, touched
function typeHere() {
  if (!usable() || state.typing !== true || $('type').getAttribute('aria-pressed') === 'true') return
  keys.focus({ preventScroll: true }); mobile?.postMessage('show-ime')
}
// The phone sends a picture only when something moved, so every picture is a reason to look again: now and
// then during a movement, and once it has come to rest.
let calm
function pictured() {
  if (spot) {
    if (performance.now() - asked > 400) look(true)
    clearTimeout(calm); calm = setTimeout(() => look(true), 180)
  }
  video.requestVideoFrameCallback?.(pictured)
}
video.requestVideoFrameCallback?.(pictured)
video.addEventListener('pointerleave', () => { spot = undefined })

// ---- Touch --------------------------------------------------------------------------------
// Sent while it happens: d = down, m = move, u = up. Coordinates are fractions of the picture.

const pointers = new Map(), usable = () => view() === 'live' && state.control === true
const clamp = v => Math.max(0, Math.min(1, v))
const touch = (kind, id, x, y) => send(kind + ' ' + id + ' ' + clamp(x).toFixed(5) + ' ' + clamp(y).toFixed(5))
function point(event) {
  const r = video.getBoundingClientRect()
  return [(event.clientX - r.left) / r.width, (event.clientY - r.top) / r.height]
}
const free = () => { for (let i = 0; i < 8; i++) if (![...pointers.values()].includes(i)) return i }
video.onpointerdown = e => {
  active = performance.now()
  if (body.dataset.panel) closePanel()
  if (body.hasAttribute('data-full')) { clearTimeout(rest); flag('idle', true) }
  if (!usable()) return
  e.preventDefault()
  if (e.pointerType === 'mouse' && e.button === 1) return send('home')
  // Not from contextmenu, which a long press on a touch screen also raises.
  if (e.pointerType === 'mouse' && (e.button === 2 || e.ctrlKey && /Mac/.test(navigator.platform))) return send('back')
  if (e.pointerType === 'mouse' && e.button !== 0) return
  if (state.typing && e.pointerType === 'mouse') keys.focus({ preventScroll: true })
  touched = e.pointerType !== 'mouse' && !pointers.size ? { x: e.clientX, y: e.clientY, t: performance.now() } : undefined
  const id = free()
  if (id === undefined) return
  scrollEnd()
  if (e.pointerType === 'mouse') pressed = { x: e.clientX, y: e.clientY }
  video.setPointerCapture(e.pointerId); pointers.set(e.pointerId, id)
  touch('d', id, ...point(e))
}
video.onpointermove = e => {
  active = performance.now()
  const id = pointers.get(e.pointerId)
  if (e.pointerType === 'mouse') {
    spot = point(e)
    if (pressed && !pressed.moved && Math.hypot(e.clientX - pressed.x, e.clientY - pressed.y) > 6) { pressed.moved = true; shape() }
    // The last question, once the mouse rests, settles what the cursor shows.
    else if (!pressed) { look(); clearTimeout(calm); calm = setTimeout(() => look(true), 180) }
  }
  if (id !== undefined) touch('m', id, ...point(e))
  if (touched && Math.hypot(e.clientX - touched.x, e.clientY - touched.y) > 12) touched = undefined
}
video.onpointerup = video.onpointercancel = video.onlostpointercapture = e => {
  const id = pointers.get(e.pointerId)
  if (id === undefined) return
  pointers.delete(e.pointerId)
  touch('u', id, ...point(e))
  if (e.pointerType === 'mouse') { pressed = undefined; shape(); look(true) }
  // After a short tap with a finger, ask the phone whether it landed on a text field. Right away: a moment later
  // the phone's own keyboard may be sliding in and the screen changing.
  if (touched && e.type === 'pointerup' && !pointers.size && performance.now() - touched.t < 600 && state.direct) {
    const at = point(e)
    tapped = performance.now(); send('o ' + clamp(at[0]).toFixed(5) + ' ' + clamp(at[1]).toFixed(5))
  }
  touched = undefined
}
video.oncontextmenu = e => e.preventDefault()
window.onblur = () => { pressed = undefined; if (pointers.size) { pointers.clear(); send('c') } }

// The wheel drags a finger (8) that follows it directly. With Ctrl two fingers (8 and 9) pinch.
let wheel, wheelTimer
const within = (v, edge) => Math.max(edge, Math.min(1 - edge, v))
function fingers(kind) {
  const w = wheel, x = w.tall ? 0 : w.gap, y = w.tall ? w.gap : 0
  touch(kind, 8, w.x - x, w.y - y)
  if (w.pinch) touch(kind, 9, w.x + x, w.y + y)
}
function scrollEnd() {
  clearTimeout(wheelTimer)
  if (wheel?.down) fingers('u')
  wheel = undefined
}
video.addEventListener('wheel', e => {
  e.preventDefault()
  if (!usable() || pointers.size) return
  active = performance.now()
  const r = video.getBoundingClientRect(), pinch = e.ctrlKey
  const unit = e.deltaMode === 1 ? 32 : e.deltaMode === 2 ? r.height * .8 : 1
  const dx = e.shiftKey && !e.deltaX ? e.deltaY : e.deltaX, dy = e.shiftKey && !e.deltaX ? 0 : e.deltaY
  if (wheel && wheel.pinch !== pinch) scrollEnd()
  if (!wheel) {
    // Android ignores a pinch narrower than 27 mm, so use the long side and start wide to zoom out.
    const [x, y] = point(e), tall = r.height >= r.width
    wheel = { pinch, tall, down: false, dx: 0, dy: 0, gap: pinch ? (dy > 0 ? .28 : .11) : 0,
      x: within(x, pinch && !tall ? .38 : .05), y: within(y, pinch && tall ? .38 : .12) }
  }
  const w = wheel
  clearTimeout(wheelTimer); wheelTimer = setTimeout(scrollEnd, 120)
  w.dx += dx * unit; w.dy += dy * unit
  if (!w.down) {
    // A finger that lands and barely moves is a tap. Wait until this is clearly a scroll.
    if (Math.hypot(w.dx, w.dy) < .03 * Math.min(r.width, r.height)) return
    w.down = true
    fingers('d')
  }
  if (pinch) w.gap = Math.max(.1, Math.min(.36, w.gap * Math.exp(-w.dy * .004)))
  else { w.x -= w.dx / r.width; w.y -= w.dy / r.height }
  w.dx = w.dy = 0
  fingers('m')
  // Lift at the limit so the next notch starts again.
  if (pinch ? w.gap === .1 || w.gap === .36 : w.x < .03 || w.x > .97 || w.y < .06 || w.y > .94) scrollEnd()
}, { passive: false })

// ---- Keyboard -----------------------------------------------------------------------------
// A hidden text box lets the browser handle layouts, dead keys, input methods and paste.

const special = new Set(['Enter', 'Backspace', 'Delete', 'Tab', 'ArrowLeft', 'ArrowRight', 'ArrowUp', 'ArrowDown', 'Home', 'End', 'PageUp', 'PageDown'])
const edits = { a: 'selectAll', c: 'copy', x: 'cut', z: 'undo', y: 'redo' }
// Cyrillic, Greek and similar layouts report their own letter, so use the key's position there.
const letter = e => /^[a-z]$/i.test(e.key) ? e.key.toLowerCase() : /^[\x00-\x7f]/.test(e.key) ? '' : (e.code || '').replace(/^Key/, '').toLowerCase()
function shortcut(e) { const l = letter(e); return l === 'z' && e.shiftKey ? 'redo' : edits[l] }

// Committed text leaves at once, but the box is only cleared between compositions. Clearing it
// during one would break Korean, Japanese and Chinese input.
let composing = false, typed = 0
function push() {
  const text = [...keys.value.slice(typed)]
  typed = keys.value.length
  if (usable()) for (let i = 0; i < text.length; i += 1000) send('t ' + text.slice(i, i + 1000).join(''))
}
function clear() { if (!composing) { push(); keys.value = ''; typed = 0 } }
keys.oninput = e => { if (!e.isComposing) clear() }
keys.addEventListener('compositionstart', () => { composing = true })
keys.addEventListener('compositionend', () => { composing = false; push(); setTimeout(clear) })
keys.onfocus = () => $('type').setAttribute('aria-pressed', true)
keys.onblur = () => $('type').setAttribute('aria-pressed', false)
keys.onkeydown = e => {
  // Safari reports the key that confirms a composition as 229 without isComposing.
  if (e.defaultPrevented || !usable() || !state.typing || e.isComposing || e.keyCode === 229) return
  active = performance.now()
  const flags = (e.shiftKey ? 1 : 0) + (e.ctrlKey || e.metaKey ? 2 : 0), edit = flags & 2 && !e.altKey && shortcut(e)
  const message = special.has(e.key) ? 'k ' + e.key + ' ' + flags : edit ? 'k ' + edit + ' 0' : ''
  if (!message) return
  e.preventDefault(); clear(); send(message)
}
const alt = { h: 'home', r: 'recent', n: 'notifications', p: 'power', k: 'type', s: 'screenshot', ArrowUp: 'volume-up', ArrowDown: 'volume-down', ArrowLeft: 'back', Enter: 'full' }
addEventListener('keydown', e => {
  if (['signin', 'busy', 'connecting'].includes(view()) || e.isComposing) return
  if (e.key === 'Escape') {
    e.preventDefault()
    return body.dataset.panel ? closePanel() : press('back')
  }
  // AltGr types characters on many layouts and arrives as Ctrl+Alt.
  if (e.altKey && !e.ctrlKey && !e.metaKey) {
    const id = alt[e.key] || alt[letter(e)]
    if (!id) return
    e.preventDefault()
    if (!e.repeat || id.startsWith('volume')) $(id).click()
  } else if (usable() && state.typing && (document.activeElement === body || document.activeElement === video) &&
    !['Shift', 'Control', 'Meta', 'CapsLock', 'Tab'].includes(e.key)) keys.focus({ preventScroll: true })
}, true)

// ---- Buttons ------------------------------------------------------------------------------

const commands = { back: 'back', home: 'home', recent: 'recent', notifications: 'shade', 'volume-up': 'vol+', 'volume-down': 'vol-' }
const press = id => { active = performance.now(); if (usable()) send(commands[id]) }
for (const id in commands) $(id).onclick = () => press(id)
$('power').onclick = () => { active = performance.now(); if (state.control) send(view() === 'off' ? 'wake' : 'sleep') }
$('wake').onclick = () => send('wake')
$('type').onclick = () => { if ($('type').getAttribute('aria-pressed') === 'true') return keys.blur(); keys.focus({ preventScroll: true }); mobile?.postMessage('show-ime') }
// Clicking a button must not take the keyboard away from the phone. The keyboard still reaches every button.
document.addEventListener('mousedown', e => { if (!['signin', 'busy', 'connecting'].includes(view()) && e.target.closest('button')) e.preventDefault() })
$('ask').onclick = () => send('ask')
$('screenshot').onclick = () => {
  const canvas = document.createElement('canvas')
  canvas.width = video.videoWidth; canvas.height = video.videoHeight
  canvas.getContext('2d').drawImage(video, 0, 0)
  if (inApp) return mobile?.postMessage('shot ' + canvas.toDataURL('image/png'))
  canvas.toBlob(data => {
    if (!data) return
    const a = document.createElement('a'), now = new Date(), two = n => String(n).padStart(2, '0')
    a.href = URL.createObjectURL(data)
    a.download = `${name} ${now.getFullYear()}-${two(now.getMonth() + 1)}-${two(now.getDate())} ${two(now.getHours())}${two(now.getMinutes())}${two(now.getSeconds())}.png`
    a.click()
    setTimeout(() => URL.revokeObjectURL(a.href), 10000)
    toast('Screenshot saved')
  })
}
$('more').onclick = e => openPanel('menu', e.currentTarget)
$('status').onclick = e => openPanel('details', e.currentTarget)
$('shortcuts').onclick = () => openPanel('help')
$('full').onclick = toggleFull
$('reveal').onclick = () => { wakeControls(); $('back').focus({ preventScroll: true }); $('back').blur() }
document.querySelectorAll('[data-close]').forEach(b => { b.onclick = closePanel })
document.querySelectorAll('[data-run]').forEach(b => { b.onclick = () => { closePanel(); $(b.dataset.run).click() } })
$('desk').addEventListener('click', e => { if (body.dataset.panel && !e.target.closest('button, video')) closePanel() })
// Where the phone's sound plays. The choice belongs to this computer and is sent at every connection.
let soundChoice = (() => { try { return localStorage.getItem('lanremote-sound') } catch { return null } })() || 'computer'
const soundOut = document.createElement('audio')
soundOut.autoplay = true
function hear(track) {
  soundOut.srcObject = new MediaStream([track])
  // A page that connected by itself may not play sound before the first click.
  // Only these count as a click, also on a touch screen.
  const play = () => soundOut.play().catch(() => { for (const t of ['pointerup', 'keydown', 'click']) addEventListener(t, play, { once: true, capture: true }) })
  play()
}
function sounds() {
  const offered = Array.isArray(state.sounds) ? state.sounds : ['phone'], now = state.sound || 'phone'
  $('sound-bar').hidden = $('menu-sound').hidden = offered.length < 2
  for (const b of document.querySelectorAll('[data-sound]')) { b.hidden = !offered.includes(b.dataset.sound); b.setAttribute('aria-pressed', b.dataset.sound === now) }
  const here = inApp ? 'this device' : 'this computer', words = { computer: 'Only on ' + here, both: 'On the phone and ' + here, phone: 'Only on the phone' }
  $('here-only').textContent = words.computer; $('here-too').textContent = words.both; $('sound-now').textContent = words[now]
}
$('sound-bar').onclick = e => openPanel('sound', e.currentTarget)
$('menu-sound').onclick = () => { closePanel(); openPanel('sound', $('more')) }
document.querySelectorAll('[data-sound]').forEach(b => { b.onclick = () => {
  soundChoice = b.dataset.sound
  try { localStorage.setItem('lanremote-sound', soundChoice) } catch { /* storage is blocked */ }
  send('audio ' + soundChoice); closePanel()
} })
$('dark').onclick = () => { send('dark ' + (state.dark ? 0 : 1)); closePanel() }
$('disconnect').onclick = () => { pause(true); leave(); mobile?.postMessage('close') }

if (desktop) {
  flag('app', true)
  for (const id of ['cap', 'frame-actions', 'pin']) $(id).hidden = false
  // Kept on top of other windows. The window has the last word and answers with the outcome.
  const pinned = on => { for (const id of ['pin', 'pin-bar']) $(id).setAttribute('aria-pressed', on) }
  pinned(location.hash.includes('top'))
  $('pin').onclick = $('pin-bar').onclick = () => { const on = $('pin').getAttribute('aria-pressed') !== 'true'; pinned(on); desktop.postMessage('top ' + (on ? 1 : 0)); closePanel() }
  desktop.addEventListener?.('message', e => { if (e.data === 'top 1' || e.data === 'top 0') pinned(e.data === 'top 1') })
  $('minimize').onclick = () => desktop.postMessage('minimize')
  $('close').onclick = () => { send('stop'); desktop.postMessage('close') }
  // The keys on the left: a screenshot, and the strip above the phone, which shows only while that key is on.
  const strip = on => { flag('strip', on); $('strip-key').setAttribute('aria-pressed', on); $('strip-key').title = on ? 'Hide the controls above the phone' : 'Show the controls above the phone'; try { localStorage.setItem('lanremote-strip', on ? '1' : '0') } catch { /* storage is blocked */ } }
  try { strip(localStorage.getItem('lanremote-strip') === '1') } catch { strip(false) }
  $('strip-key').onclick = () => strip(!body.hasAttribute('data-strip'))
  $('shot-key').onclick = () => $('screenshot').onclick()
  $('side').hidden = false
  // Dragging the frame moves the phone, its corners resize it. So does the space above it, and the glass while it shows
  // no picture.
  const edgeAt = (x, y) => {
    const d = $('device').getBoundingClientRect(), s = $('screen').getBoundingClientRect(), band = 28
    if (x > s.left && x < s.right && y > s.top && y < s.bottom || y < d.top - 3) return ''
    const v = y < d.top + band ? 't' : y > d.bottom - band ? 'b' : '', h = x < d.left + band ? 'l' : x > d.right - band ? 'r' : ''
    return v && h ? v + h : ''
  }
  const cursors = { tl: 'nwse-resize', br: 'nwse-resize', tr: 'nesw-resize', bl: 'nesw-resize' }
  const plain = e => e.target.closest('button, input, label, .panel, #bar')
  document.addEventListener('mousemove', e => { body.style.cursor = e.buttons || plain(e) ? '' : cursors[edgeAt(e.clientX, e.clientY)] || '' })
  document.addEventListener('mousedown', e => {
    if (e.button || plain(e) && !e.target.closest('#bar') || e.target.closest('#bar button')) return
    const edge = e.target.closest('#bar') ? '' : edgeAt(e.clientX, e.clientY)
    if (edge) desktop.postMessage('size ' + edge)
    else if (view() !== 'live' || !e.target.closest('#screen')) desktop.postMessage('drag')
  })
  desktop.postMessage('ready')
}
if (inApp) {
  flag('app-phone', true)
  $('remember-text').textContent = 'Stay signed in on this device'
  $('forget-text').textContent = 'Forget this device'
}
window.addEventListener('message', e => {
  if (!inApp || e.data !== 'LanRemoteControls' || !e.ports.length) return
  mobile = e.ports[0]
  mobile.onmessage = m => {
    if (m.data === 'ime-hidden') keys.blur()
    else if (m.data === 'saved') toast('Screenshot saved')
    else if (m.data === 'not-saved') toast('The screenshot could not be saved')
    // Android's Back belongs to the other phone while it is on the screen.
    else if (m.data === 'back') {
      mobile.postMessage('back-ok')
      body.dataset.panel ? closePanel() : view() === 'live' && state.control ? press('back') : mobile.postMessage('close')
    }
  }
  if (video.videoWidth && !['signin', 'busy', 'connecting'].includes(view())) mobile.postMessage('orient ' + body.dataset.orient)
})
$('forget').onclick = () => { send('forget'); keep(null); typedKey = null; leave() }
let handedOver = false
$('own-window').onclick = () => {
  const height = Math.round(screen.availHeight * .86), ratio = video.videoWidth / video.videoHeight || .45
  const w = ratio > 1 ? Math.round(screen.availWidth * .6) : Math.round(height * ratio), h = ratio > 1 ? Math.round(w / ratio) : height
  window.handoff = { typedKey, tab }
  handedOver = true
  if (!open(location.pathname + '#window', 'lanremote-' + location.host, `popup,width=${w},height=${h}`)) { handedOver = false; toast('Allow pop-ups for this page to open its own window.') }
  closePanel()
}

$('signin').onsubmit = e => {
  e.preventDefault()
  pause(false)
  fail('')
  handedOver = false
  if (body.hasAttribute('data-known')) return connect()
  const password = $('password').value
  password ? connect({ password }) : fail('Enter the password.')
}
$('use-password').onclick = () => { keep(null); typedKey = null; flag('known'); $('password').focus() }
$('take-over').onclick = () => connect({ ...pending, takeover: true })
for (const id of ['busy-cancel', 'connect-cancel', 'consent-cancel', 'give-up']) $(id).onclick = () => leave()
$('show-password').onclick = e => {
  const on = $('password').type === 'password', button = e.currentTarget
  $('password').type = on ? 'text' : 'password'
  button.setAttribute('aria-pressed', on); button.setAttribute('aria-label', on ? 'Hide password' : 'Show password')
}
window.onpagehide = () => send('stop')
window.onpageshow = e => { if (e.persisted) location.reload() }
document.addEventListener('visibilitychange', () => { if (document.visibilityState === 'visible') { video.play().catch(() => {}); if (view() === 'lost') reconnect() } })

// After "Disconnect" a reload must not connect again by itself.
const pause = on => { try { on ? sessionStorage.setItem('lanremote-paused', 1) : sessionStorage.removeItem('lanremote-paused') } catch { /* storage is blocked */ } }
const paused = () => { try { return !!sessionStorage.getItem('lanremote-paused') } catch { return false } }

const tell = () => {
  const now = new Date()
  $('clock').textContent = now.toLocaleTimeString([], { hour: '2-digit', minute: '2-digit', hour12: false })
  $('date').textContent = now.toLocaleDateString([], { weekday: 'long', month: 'long', day: 'numeric' })
}
tell(); setInterval(tell, 10000)
requestAnimationFrame(() => requestAnimationFrame(() => flag('ready', true)))

;(async () => {
  if (edge) fill(true)
  let hello
  try { hello = await (await fetch('/api/hello', { cache: 'no-store' })).json(); rename(hello.name) } catch { /* shown below */ }
  if (!hello) return leave('The phone is not answering. Check that hosting is on and both are on the same network.')
  if (!hello.passwordSet) return leave('Set a password in LanRemote on the phone first.')
  if ((device || typedKey) && !paused()) return connect()
  leave()
})()
