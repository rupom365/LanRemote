import assert from 'node:assert/strict'
import {detect, platforms, link} from './public/downloads.js'

const cases = [
  [{ua:'Windows NT 10.0; Win64; x64'}, ['windows',0]],
  [{platform:'Win32',bitness:'32',wow64:true}, ['windows',0]],
  [{platform:'Win32',bitness:'32'}, ['windows',1]],
  [{platform:'Win32'}, ['windows']],
  [{platform:'MacIntel',architecture:'arm'}, ['mac',0]],
  [{platform:'macOS',architecture:'x86'}, ['mac',1]],
  [{ua:'Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7)'}, ['mac']],
  [{platform:'MacIntel',touch:5}, ['browser']],
  [{ua:'Mozilla/5.0 (iPhone; CPU iPhone OS 17)'}, ['browser']],
  [{ua:'Mozilla/5.0 (Linux; Android 15)'}, ['android',0]],
  [{platform:'Linux x86_64',ua:'Ubuntu'}, ['linux',0]],
  [{platform:'Linux x86_64',ua:'Fedora'}, ['linux',1]],
  [{platform:'Linux x86_64'}, ['linux',2]],
  [{platform:'Linux aarch64'}, ['browser']],
  [{ua:'X11; CrOS x86_64'}, ['browser']],
  [{}, []]
]
for(const [signals,expected] of cases) assert.deepEqual(detect(signals),expected)
const urls=Object.values(platforms).flatMap(p=>p.builds.map(([name])=>link(name)))
assert.equal(new Set(urls).size,14)
for(const url of urls) assert.match(url,/^https:\/\/github\.com\/rupom365\/LanRemote\/releases\/download\/v3\.0\.0\/LanRemote-3\.0\.0-/)
console.log('Passed',cases.length,'device cases and',urls.length,'release links.')
