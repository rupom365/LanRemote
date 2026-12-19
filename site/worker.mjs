import {packages, stable, latest} from './public/downloads.js'

export function metadata(release) {
  const version=release.tag_name?.replace(/^v/,'')
  if (!stable(version) || release.tag_name!=='v'+version || release.draft!==false || release.prerelease!==false)
    throw Error('Not a stable release')
  const files=new Map(release.assets.filter(a=>a.state==='uploaded').map(a=>[a.name,a.size]))
  if (!files.has('SHA256SUMS.txt')) throw Error('No checksums')
  const sizes={}
  for (const suffix of packages) {
    const bytes=files.get('LanRemote-'+version+'-'+suffix)
    if (!Number.isSafeInteger(bytes) || bytes<=0) throw Error('Incomplete release')
    sizes[suffix]=bytes
  }
  return {version,sizes}
}

// The checksum file remains public even if the shared GitHub API quota is exhausted.
export function manifest(text) {
  const names=new Set(text.trim().split(/\r?\n/).map(line=>line.match(/^[a-f0-9]{64}  (\S+)$/)?.[1]))
  const version=[...names][0]?.match(/^LanRemote-([\d.]+)-/)?.[1]
  if (!stable(version) || !packages.every(s=>names.has('LanRemote-'+version+'-'+s))) throw Error('Incomplete manifest')
  return {version}
}
async function github(url) {
  const res=await fetch(url,{headers:{'User-Agent':'LanRemote-Site'},signal:AbortSignal.timeout(5000)})
  if (!res.ok) throw Error('GitHub unavailable')
  return res
}
export default {
  async fetch(request,env,ctx) {
    const url=new URL(request.url)
    if (url.hostname === 'remotelan.rupom.dev') {
      url.protocol = 'https:'
      url.host = 'lanremote.rupom.dev'
      url.port = ''
      return Response.redirect(url.toString(), 308)
    }
    if (url.pathname!=='/api/release') return env.ASSETS.fetch(request)
    if (request.method!=='GET') return new Response(null,{status:405})
    // Keep the short edge cache independent from the zone's default browser TTL.
    const key=new Request(url.origin+'/api/release?window='+Math.floor(Date.now()/300000))
    const cache=caches.default
    const cached=await cache.match(key)
    if (cached) return Response.json(await cached.json(),{headers:{'Cache-Control':'no-store'}})
    let data
    try {
      data=metadata(await (await github('https://api.github.com/repos/rupom365/LanRemote/releases/latest')).json())
    } catch {
      try { data=manifest(await (await github(latest+'/download/SHA256SUMS.txt')).text()) }
      catch { return new Response(null,{status:503}) }
    }
    const response=Response.json(data,{headers:{'Cache-Control':'public, max-age=300','X-Content-Type-Options':'nosniff'}})
    ctx.waitUntil(cache.put(key,response))
    return Response.json(data,{headers:{'Cache-Control':'no-store'}})
  }
}
