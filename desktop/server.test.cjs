const test=require('node:test')
const assert=require('node:assert/strict')
const {host,network,fingerprint}=require('./server.cjs')
const {once}=require('node:events')
const path=require('node:path')

test('only private IPv4 addresses and Mesh',()=>{
  for(const ip of ['127.0.0.1','192.169.0.1','172.32.0.1','100.112.0.0','8.8.8.8','::1'])assert.equal(network(ip),undefined)
  assert.equal(network('172.31.4.5'),'lan')
  assert.equal(network('100.111.255.254'),'mesh')
})
for(const mesh of [false,true])test(mesh?'Mesh':'LAN',async t=>{
  const {createSecret,publicKey,sign,fingerprint:viewerCode}=await import('../web/trust-crypto.js')
  const ip=mesh?'100.96.0.3':'192.168.0.3',peer=ip.replace(/3$/,'4'),password='sample test password'
  const devices=[]
  const instance=host({web:path.resolve(__dirname,'../web'),ip,password,devices,display:{id:'screen'},
    input:true,update(){},disconnect(){},offer:async()=> 'answer'})
  t.after(()=>instance.stop())
  const {server}=instance
  // Route loopback requests through a simulated adapter without exposing the test server.
  server.prependListener('request',req=>{
    Object.defineProperties(req.socket,{localAddress:{value:ip,configurable:true},remoteAddress:{value:peer,configurable:true}})
    req.headers.host=ip+':'+req.socket.localPort
  })
  server.listen(0,'127.0.0.1')
  await once(server,'listening')
  const port=server.address().port,origin='http://'+ip+':'+port
  const request=(route,data,cookie='',source=origin)=>fetch('http://127.0.0.1:'+port+'/api/'+route,
    {method:data?'POST':'GET',headers:{cookie,origin:source},body:data?JSON.stringify(data):undefined})
  assert.equal((await request('status')).status,401)
  assert.equal((await request('auth',{password},'','http://example.com')).status,403)
  assert.equal((await request('auth',{password})).status,mesh?401:200)
  const secret=createSecret(),key=publicKey(secret)
  const challenge=pair=>request('trust',{action:'challenge',key,pair})
  assert.equal((await challenge(true)).status,403)
  instance.pair()
  for(const pair of [true,false]){
    const {nonce}=await (await challenge(pair)).json()
    const purpose=pair?(mesh?'mesh-pair':'pair'):(mesh?'mesh':'login')
    const signature=sign(secret,['LanRemote-v1',purpose,nonce,key].join('|'))
    const prove=()=>request('trust',{key,action:'prove',nonce,pair,signature})
    const response=await prove()
    assert.equal(response.status,200)
    assert.equal((await prove()).status,403)
    if(pair){
      assert.equal(response.headers.get('set-cookie'),null)
      assert.equal(fingerprint(key),viewerCode(key))
      instance.approve('wrong')
      assert.equal(devices.length,0)
      instance.approve(viewerCode(key))
      assert.equal(devices.length,1)
    }else{
      const cookie=response.headers.get('set-cookie').split(';')[0]
      assert.equal((await request('status',null,cookie)).status,200)
      const {sessionID}=await (await request('offer',{sdp:'offer'},cookie)).json()
      assert.ok(instance.accepts(sessionID))
      await request('logout',{},cookie)
      assert.equal(instance.accepts(sessionID),false)
      assert.equal((await request('status',null,cookie)).status,401)
    }
  }
})
