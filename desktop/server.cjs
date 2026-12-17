const http = require('node:http')
const os = require('node:os')
const crypto = require('node:crypto')
const fs = require('node:fs')
const path = require('node:path')
const {isIPv4} = require('node:net')
const {version} = require('./package.json')

function network(ip) {
  if (!isIPv4(ip)) return
  const [a,b] = ip.split('.').map(Number)
  if (a===100 && b>=96 && b<=111) return 'mesh'
  if (a===10 || (a===172 && b>=16 && b<=31) || (a===192 && b===168)) return 'lan'
}
function addresses() {
  return Object.entries(os.networkInterfaces()).flatMap(([name,list]) =>
    list.filter(a => !a.internal && network(a.address) &&
      (network(a.address)!=='mesh' || /warp|cloudflare|^utun\d+$/.test(name)))
      .map(a => ({ip:a.address,name,zone:network(a.address)})))
}
const token = () => crypto.randomBytes(16).toString('hex')
const fingerprint = key => crypto.createHash('sha256').update(key).digest('hex')
  .slice(0,12).toUpperCase().match(/..../g).join(' ')

function proof(key,signature,purpose,nonce) {
  if (typeof signature!=='string' || !/^[0-9a-f]{128}$/.test(signature)) return false
  try {
    const coordinate = start => Buffer.from(key.slice(start,start+64),'hex').toString('base64url')
    const publicKey = crypto.createPublicKey({format:'jwk',key:{
      kty:'EC',crv:'P-256',x:coordinate(0),y:coordinate(64)
    }})
    return crypto.verify('sha256',Buffer.from(['LanRemote-v1',purpose,nonce,key].join('|')),
      {key:publicKey,dsaEncoding:'ieee-p1363'},Buffer.from(signature,'hex'))
  } catch { return false }
}
const types = {'.html':'text/html','.css':'text/css','.js':'text/javascript',
  '.png':'image/png','.svg':'image/svg+xml','.webmanifest':'application/manifest+json'}

function host(options) {
  const {ip,web,devices,display,input,audio,platform,offer,disconnect,update} = options
  const zone = network(ip), mesh = zone==='mesh'
  const cookies = new Map(), challenges = new Map(), attempts = new Map()
  let deadline=0, pending, active, stopped=false
  const password = crypto.createHash('sha256').update(options.password).digest()
  const info = {service:'lanremote',name:os.hostname(),version,platform,deviceType:'desktop',
    passwordRequired:true,passwordSet:true,deviceTrust:true,lan:[]}
  const files = new Map(fs.readdirSync(web).filter(n=>types[path.extname(n)])
    .map(n=>['/'+n,fs.readFileSync(path.join(web,n))]))
  function close(id) {
    if (active && active.id===id) {
      active=null
      disconnect(id)
      update()
    }
  }
  function cleanup() {
    for (const map of [cookies,challenges,attempts])
      for (const [k,v] of map) if (v.until<=Date.now()) map.delete(k)
    if (active && !cookies.has(active.cookie)) close(active.id)
    if (deadline && deadline<=Date.now()) {deadline=0;pending=null;update()}
  }
  async function handle(req,res) {
    const peer=req.socket.remoteAddress
    const send=(status,obj)=>{res.writeHead(status);res.end(JSON.stringify(obj))}
    const deny=(status=403,error='Access denied')=>send(status,{error,authRequired:status===401})
    const ok=(data={ok:true})=>send(200,data)
    const url=req.url.split('?')[0]
    const get=req.method==='GET'
    res.setHeader('Content-Type','application/json')
    res.setHeader('Cache-Control','no-store')
    res.setHeader('X-Content-Type-Options','nosniff')
    res.setHeader('X-Frame-Options','DENY')
    if (stopped || !zone || network(peer)!==zone || req.socket.localAddress!==ip ||
        req.headers.host!==ip+':'+req.socket.localPort ||
        ((!get || req.headers.origin) && req.headers.origin!=='http://'+req.headers.host)) return deny()
    if (get && !url.startsWith('/api/')) {
      const file=url==='/' || url.startsWith('/display/') ? '/index.html' : url
      if (!files.has(file)) return deny(404)
      res.setHeader('Content-Type',types[path.extname(file)])
      return res.end(files.get(file))
    }
    let body={}
    if (!get) {
      let size=0
      const chunks=[]
      for await (const chunk of req) {
        if ((size+=chunk.length)>131072) return deny(413)
        chunks.push(chunk)
      }
      if (size) body=JSON.parse(Buffer.concat(chunks))
      if (!body || typeof body!=='object' || stopped) return deny(400)
    }
    cleanup()
    const cookie=req.headers.cookie?.match(/(?:^|; *)tr_direct=([a-f0-9]{32})(?:;|$)/)?.[1]
    const authorized=cookies.get(cookie)?.peer===peer
    if (get && url==='/api/hello') return ok({...info,authenticated:authorized})
    function login() {
      if (cookies.size>=128) return deny(429)
      const id=token()
      cookies.set(id,{peer,until:Date.now()+43200000})
      res.setHeader('Set-Cookie','tr_direct='+id+'; Path=/; HttpOnly; SameSite=Strict')
      ok()
    }
    if (req.method==='POST' && ['/api/auth','/api/trust'].includes(url)) {
      const rate=attempts.get(peer) || {count:0,until:Date.now()+60000}
      if ((!attempts.has(peer) && attempts.size>=256) || ++rate.count>20) return deny(429)
      attempts.set(peer,rate)
      if (url==='/api/auth') {
        if (mesh || typeof body.password!=='string' || !crypto.timingSafeEqual(password,
          crypto.createHash('sha256').update(body.password).digest())) return deny(401)
        return login()
      }
      const {key,pair,nonce,signature}=body
      if (typeof key!=='string' || !/^[a-f0-9]{128}$/.test(key) || typeof pair!=='boolean') return deny()
      if (pair ? !deadline || pending || active : !devices.some(d=>d.key===key && d.zone===zone)) return deny()
      const purpose=pair ? (mesh?'mesh-pair':'pair') : (mesh?'mesh':'login')
      if (body.action==='challenge' && challenges.size<256) {
        const id=token()
        challenges.set(id,{peer,key,purpose,until:Date.now()+30000})
        return ok({nonce:id})
      }
      const saved=challenges.get(nonce)
      challenges.delete(nonce)
      if (body.action!=='prove' || !saved || saved.peer!==peer || saved.key!==key ||
        saved.purpose!==purpose || !proof(key,signature,purpose,nonce)) return deny()
      if (!pair) return login()
      pending={key,zone,code:fingerprint(key),peer}
      update()
      return ok({pending:true})
    }
    if (!authorized) return deny(401,'Sign in to connect')
    if (get && url==='/api/status') return ok({...info,screenRecording:true,displays:[display],
      virtualDisplays:false,permissions:{input,clipboard:false,files:false},meshAudio:audio,codecs:['H264','VP8']})
    if (req.method==='POST' && url==='/api/logout') {
      cookies.delete(cookie)
      if (active?.cookie===cookie) close(active.id)
      return ok()
    }
    if (req.method==='POST' && url==='/api/offer') {
      if (deadline || active && active.cookie!==cookie) return deny(409,'Host busy')
      if (typeof body.sdp!=='string') return deny(400)
      close(active?.id)
      const id=token()
      active={id,cookie,peer}
      update()
      try {
        const sdp=await offer(id,body)
        if (active?.id!==id) return deny(409)
        return ok({sessionID:id,sdp})
      } catch {close(id);return deny(503,'Could not negotiate screen sharing')}
    }
    if (active && active.cookie===cookie) {
      const prefix='/api/sessions/'+active.id
      if (url===prefix && req.method==='DELETE') {close(active.id);return ok()}
      if (url===prefix+'/audio' && audio && req.method==='POST') return ok({sdp:await offer(active.id,body)})
      if (url===prefix+'/stats' && get) return ok({})
    }
    deny(404,'This feature is unavailable on this host')
  }
  const server=http.createServer({requestTimeout:15000,headersTimeout:10000},(req,res)=>
    handle(req,res).catch(()=>{if (!res.headersSent) res.writeHead(400);res.end('{}')}))
  server.maxConnections=64
  const timer=setInterval(cleanup,1000).unref()
  return {server,close,
    state:()=>({pending,deadline,viewer:active?.peer}),
    accepts:id=>!!active && active.id===id && input && !stopped,
    pair(){if (!active) {pending=null;deadline=Date.now()+120000;challenges.clear();update()}},
    cancel(){deadline=0;pending=null;challenges.clear();update()},
    approve(code){
      cleanup()
      if (!pending || code!==pending.code || !deadline) return
      if (!devices.some(d=>d.key===pending.key && d.zone===zone)) devices.push({key:pending.key,zone})
      this.cancel()
    },
    stop(){stopped=true;clearInterval(timer);cookies.clear();close(active?.id);server.close();server.closeAllConnections()}
  }
}
module.exports={host,network,addresses,fingerprint}
