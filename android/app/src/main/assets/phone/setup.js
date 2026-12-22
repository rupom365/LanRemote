'use strict'
// Served without encryption on an address that requires HTTPS. Nobody signs in here.
const secure = 'https://' + location.host + '/' + location.hash
// The phone no longer accepts a key that was handed out over HTTP.
try { localStorage.removeItem('lanremote-device') } catch { /* storage is blocked */ }
document.getElementById('open').href = secure
// A browser that trusts the phone can reach the encrypted page. Any other shows an error before it gets there.
fetch('https://' + location.host + '/api/hello', { mode: 'no-cors', cache: 'no-store' }).then(() => location.replace(secure), () => {
  document.getElementById('title').textContent = 'Trust this phone once'
  document.getElementById('lead').hidden = true
  document.getElementById('steps').hidden = false
})
