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
const {default:worker,metadata,manifest}=await import('./worker.mjs')
for (const path of ['/', '/guide', '/security?ref=old', '/mesh', '/api/release', '/valley.webp', '//other.example/path']) {
  const res = await worker.fetch(new Request('https://remotelan.rupom.dev'+path))
  assert.equal(res.status,308)
  assert.equal(res.headers.get('Location'),'https://lanremote.rupom.dev'+path)
}
const asset = await worker.fetch(new Request('https://lanremote.rupom.dev/guide'), {ASSETS:{fetch:()=>new Response('guide')}})
assert.equal(await asset.text(),'guide')
const files=Object.values(platforms).flatMap(p=>p.builds.map(([name])=>name))
assert.equal(new Set(files).size,14)
for (const version of ['3.0.0','3.10.1','12.20.987']) {
  const assets=files.map(f=>({name:'LanRemote-'+version+'-'+f,state:'uploaded',size:12345}))
  const checksums=assets.map(a=>'a'.repeat(64)+'  '+a.name).join('\n')
  const release={tag_name:'v'+version,draft:false,prerelease:false,assets:[...assets,{name:'SHA256SUMS.txt',state:'uploaded',size:555}]}
  assert.equal(metadata(release).version,version)
  assert.equal(manifest(checksums).version,version)
  assert.throws(()=>metadata({...release,prerelease:true}))
  assert.throws(()=>metadata({...release,assets}))
  assert.throws(()=>metadata({...release,tag_name:'v'+version+'-beta.2'}))
  assert.throws(()=>manifest(checksums.slice(12)))
  for(const f of files)assert.equal(link(f,version),'https://github.com/rupom365/LanRemote/releases/download/v'+version+'/LanRemote-'+version+'-'+f)
}
console.log('Verified 16 device cases, release filtering, checksum fallback and 14 download links at three versions.')
