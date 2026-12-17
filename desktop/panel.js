const $=id=>document.getElementById(id)
const call=desktop.command
const error=e=>{$('error').textContent=e.message||e}
let config,stream,pc,current,sound,nextTime=0,remainder=new Uint8Array(),state={}
async function refresh(){
  config=await call('info')
  $('about').textContent='LanRemote   ·   '+config.version+'   ·   '+(config.mac?'macOS':'Linux')+' '+config.arch
  $('ip').replaceChildren(...config.addresses.map(a=>new Option(a.ip+' · '+a.name,a.ip)))
  $('screen').replaceChildren(...(config.wayland?[new Option('System picker','picker')]:config.screens.map(s=>new Option(s.label,s.id))))
  $('wayland').hidden=!config.wayland
  $('ip').onchange()
}
$('ip').onchange=()=>{
  const zone=config.addresses.find(a=>a.ip===$('ip').value)?.zone
  $('mesh').hidden=zone!=='mesh'
  $('pw').hidden=zone!=='lan'
  $('start').disabled=!zone
  error(zone?'':'No private address available. Check your connection and refresh.')
}
function render(s){
  state=s
  $('config').hidden=!!s.sharing
  $('live').hidden=!s.sharing
  $('address').textContent=s.sharing
  $('badge').textContent=s.viewer?'Viewer connected':s.sharing?'Sharing':'Offline'
  $('viewer').textContent=s.viewer?'Connected from '+s.viewer:'Waiting for a viewer'
  $('pair').disabled=!!(s.viewer||s.deadline)
  $('review').hidden=!s.deadline
  $('prompt').textContent=s.pending?'Compare all three groups with the code on '+s.pending.peer+'.':'Choose Pair with PC on the viewer within two minutes.'
  $('code').textContent=s.pending?.code||''
  $('approve').hidden=!s.pending
  $('devices').replaceChildren()
  if(!s.devices.length) $('devices').textContent='No devices paired.'
  s.devices.forEach((d,i)=>{
    const row=document.createElement('div'),button=document.createElement('button')
    row.className='device'
    row.textContent=d.zone.toUpperCase()+'   ·   '+d.code
    button.textContent=s.sharing?'Stop and revoke':'Revoke'
    button.onclick=()=>call('forget',i)
    row.append(button)
    $('devices').append(row)
  })
}
function tab(view){
  $('hosting').hidden=view
  $('client').hidden=!view
  $('share').setAttribute('aria-pressed',!view)
  $('view').setAttribute('aria-pressed',view)
  error('')
}
$('share').onclick=()=>tab(false)
$('view').onclick=()=>tab(true)
$('refresh').onclick=refresh
$('end').onclick=()=>call('stop')
$('pair').onclick=()=>call('pair')
$('cancel').onclick=()=>call('cancel')
$('approve').onclick=()=>call('approve',state.pending.code)
document.querySelector('form').onsubmit=e=>{
  e.preventDefault()
  error('')
  call('viewer',$('remote').value).catch(error)
}
function release(){
  pc?.close()
  pc=null
  stream?.getTracks().forEach(t=>t.stop())
  stream=null
  sound?.close()
  sound=null
  remainder=new Uint8Array()
  nextTime=0
}
function pcm(chunk){
  if(!sound)return
  const bytes=new Uint8Array(remainder.length+chunk.length)
  bytes.set(remainder);bytes.set(chunk,remainder.length)
  const frames=Math.floor(bytes.length/4)
  remainder=bytes.slice(frames*4)
  if(!frames || nextTime>sound.currentTime+.4)return
  const samples=new Int16Array(bytes.buffer,0,frames*2)
  const buffer=sound.createBuffer(2,frames,48000)
  for(let c=0;c<2;c++){
    const values=buffer.getChannelData(c)
    for(let j=0;j<frames;j++)values[j]=samples[2*j+c]/32768
  }
  const source=sound.createBufferSource()
  source.buffer=buffer
  source.connect(sound.destinationTrack)
  nextTime=Math.max(nextTime,sound.currentTime+.02)
  source.start(nextTime)
  nextTime+=buffer.duration
}
$('start').onclick=async()=>{
  const password=$('password').value, audio=$('sound').checked
  if(!$('pw').hidden && password.length<12)return error('Use at least 12 characters.')
  error('')
  $('config').inert=true
  $('start').disabled=true
  try{
    await call('select',$('screen').value)
    stream=await navigator.mediaDevices.getDisplayMedia({video:{frameRate:30},audio:config.mac&&audio})
    const track=stream.getVideoTracks()[0]
    track.onended=()=>call('stop')
    const {width,height}=track.getSettings()
    if(audio && !config.mac){
      sound=new AudioContext({sampleRate:48000})
      await sound.resume()
      sound.destinationTrack=sound.createMediaStreamDestination()
      stream.addTrack(sound.destinationTrack.stream.getAudioTracks()[0])
      await call('sound')
    }
    if(audio && !stream.getAudioTracks().length)throw Error('Computer audio unavailable. Check permissions or turn sound off.')
    await call('start',{ip:$('ip').value,password,width,height,audio,control:$('control').checked})
    $('password').value=''
  }catch(e){release();await call('stop');error(e)}
  finally{$('config').inert=false;$('start').disabled=false}
}
function input(data){
  if(typeof data==='string'){
    if(data.length>4096)return
    try{const msg=JSON.parse(data)
      if(msg.type==='text' && typeof msg.text==='string')return {text:msg.text}
    }catch{}
    return
  }
  if(!data.byteLength)return
  const v=new DataView(data),type=v.getUint8(0),n=data.byteLength
  if((type===5||type===6)&&n>=4&&n===4+v.getUint8(3))
    return {key:new TextDecoder().decode(data.slice(4)),down:type===5}
  if(n!==[0,10,11,11,15][type])return
  const off=type===1?2:3
  const event={}
  if(type!==4 || v.getUint8(2)&2){
    event.x=v.getUint16(off,true)/65535
    event.y=v.getUint16(off+2,true)/65535
  }
  if(type===2||type===3){event.button=v.getUint8(2);event.down=type===2}
  if(type===4){
    event.dx=v.getFloat32(7,true)
    event.dy=v.getFloat32(11,true)
    if(!Number.isFinite(event.dx)||!Number.isFinite(event.dy))return
  }
  return event
}
async function offer({id,index,sdp,audio,fps,maxBitrateMbps}){
  try{
    if(!pc || current!==id){
      current=id
      const peer=pc=new RTCPeerConnection({iceServers:[]})
      const timeout=setTimeout(()=>{if(pc===peer && peer.connectionState!=='connected')call('ended',id)},30000)
      peer.onconnectionstatechange=()=>{
        if(peer.connectionState==='connected')clearTimeout(timeout)
        if(['failed','disconnected','closed'].includes(peer.connectionState))call('ended',id)
      }
      peer.ondatachannel=({channel})=>{
        channel.binaryType='arraybuffer'
        channel.onmessage=({data})=>{
          if(pc!==peer || !$('control').checked)return
          const event=input(data)
          if(event)call('input',{id,event})
        }
      }
    }
    const peer=pc
    await peer.setRemoteDescription({type:'offer',sdp})
    for(const track of stream.getTracks()){
      if(track.kind==='audio' && (audio===false || !sdp.includes('m=audio')))continue
      if(!peer.getSenders().some(s=>s.track===track))peer.addTrack(track,stream)
    }
    await peer.setLocalDescription(await peer.createAnswer())
    const video=peer.getSenders().find(s=>s.track?.kind==='video')
    const params=video.getParameters()
    if(params.encodings.length){
      params.encodings[0].maxBitrate=maxBitrateMbps===3?3000000:12000000
      params.encodings[0].maxFramerate=Math.min(30,Math.max(1,Number(fps)||30))
      await video.setParameters(params).catch(()=>{})
    }
    if(peer.iceGatheringState!=='complete')await new Promise(resolve=>{
      peer.onicegatheringstatechange=()=>{if(peer.iceGatheringState==='complete')resolve()}
      setTimeout(resolve,4000)
    })
    await call('answer',{index,sdp:peer.localDescription.sdp})
  }catch{await call('answer',{index})}
}
desktop.events((type,data)=>{
  if(type==='state')render(data)
  if(type==='stop')release()
  if(type==='error')error(data)
  if(type==='offer')offer(data)
  if(type==='pcm')pcm(data)
  if(type==='disconnect' && current===data){pc?.close();pc=null}
})
refresh().catch(error)
