'use strict'
// Served without encryption on an address that requires HTTPS. Nobody signs in here.
const $ = id => document.getElementById(id)
const secure = 'https://' + location.host + '/' + location.hash
// The phone no longer accepts a key that was handed out over HTTP.
try { localStorage.removeItem('lanremote-device') } catch { /* storage is blocked */ }
$('open').href = secure
$('where').textContent = 'Phone at ' + location.host

// The steps for this kind of device, chosen from the browser and changeable with the tabs.
const ua = navigator.userAgent, platform = navigator.userAgentData?.platform || navigator.platform || ''
const guess = /iPhone|iPad|iPod/.test(ua) || (/Mac/.test(platform) && navigator.maxTouchPoints > 1) ? 'iphone'
  : /Android/.test(ua) ? 'android' : /Mac/.test(platform) ? 'mac' : /Linux|X11|CrOS/.test(platform + ua) ? 'linux' : 'windows'
const tabs = [...document.querySelectorAll('[role=tab]')]
function choose(os) {
  for (const t of tabs) {
    const on = t.dataset.os === os; t.setAttribute('aria-selected', on); t.tabIndex = on ? 0 : -1
    if (on) t.parentElement.scrollLeft = t.offsetLeft - (t.parentElement.clientWidth - t.offsetWidth) / 2 // in view on a narrow screen
  }
  for (const e of document.querySelectorAll('[data-for]')) e.hidden = !e.dataset.for.split(' ').includes(os)
}
tabs.forEach((t, i) => {
  t.onclick = () => choose(t.dataset.os)
  t.onkeydown = e => {
    const step = { ArrowRight: 1, ArrowLeft: -1 }[e.key]; if (!step) return
    const next = tabs[(i + step + tabs.length) % tabs.length]; choose(next.dataset.os); next.focus(); e.preventDefault()
  }
})
choose(guess)

// The clipboard API needs a secure page, and this one is not. Selecting the text and copying it works everywhere.
for (const b of document.querySelectorAll('.copy')) b.onclick = () => {
  const code = b.previousElementSibling, range = document.createRange(), selection = getSelection()
  range.selectNodeContents(code); selection.removeAllRanges(); selection.addRange(range)
  let done = false; try { done = document.execCommand('copy') } catch { /* not allowed */ }
  selection.removeAllRanges()
  b.textContent = done ? 'Copied' : 'Select and copy'; b.classList.toggle('done', done)
  setTimeout(() => { b.textContent = 'Copy'; b.classList.remove('done') }, 1800)
}

// A browser that trusts the phone can reach the encrypted page. Any other fails before it gets there.
let first = true, busy = false
async function check() {
  if (busy) return
  busy = true
  try {
    await fetch('https://' + location.host + '/api/hello', { mode: 'no-cors', cache: 'no-store' })
    $('state').dataset.ok = ''; $('state-text').textContent = 'Trusted. Opening the phone…'; $('state').hidden = false
    location.replace(secure)
  } catch {
    if (first) {
      first = false
      $('title').textContent = 'Trust this phone once'
      $('lead').hidden = true; $('state').hidden = false; $('steps').hidden = false
    }
  } finally { busy = false }
}
$('again').onclick = () => { $('state-text').textContent = 'Checking…'; check().then(() => { if (!('ok' in $('state').dataset)) $('state-text').textContent = 'Not trusted on this device yet' }) }
check()
setInterval(() => { if (document.visibilityState === 'visible') check() }, 4000)
