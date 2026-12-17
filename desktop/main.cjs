const {app,BrowserWindow,ipcMain,desktopCapturer,screen,session,systemPreferences,powerMonitor,Menu,Tray,nativeImage} = require('electron')
const {spawn} = require('node:child_process')
const fs = require('node:fs')
const path = require('node:path')
const {pathToFileURL} = require('node:url')
const {host,addresses,network,fingerprint} = require('./server.cjs')

const mac=process.platform==='darwin'
const wayland=!mac && (process.env.XDG_SESSION_TYPE==='wayland' || !!process.env.WAYLAND_DISPLAY)
const root=app.isPackaged ? process.resourcesPath : __dirname
const web=app.isPackaged ? path.join(root,'web') : path.join(__dirname,'../web')
const panel=path.join(__dirname,'panel.html')
const store=path.join(app.getPath('userData'),'approved.json')
const devices=fs.existsSync(store) ? JSON.parse(fs.readFileSync(store,'utf8')) : []
let sharingScreen,win,service,input,monitor,tray,selected,sharing,sequence=0
const jobs=new Map()
const channel=(...args)=>{if(win && !win.isDestroyed()) win.webContents.send('event',...args)}
function update(){
  channel('state',{...service?.state(),sharing,devices:devices.map(d=>({zone:d.zone,code:fingerprint(d.key)}))})
}
function persist(){
  fs.writeFileSync(store+'.tmp',JSON.stringify(devices),{mode:0o600})
  fs.renameSync(store+'.tmp',store)
  update()
}
function stop(){
  selected=null
  const current=service
  sharing=null
  service=null
  current?.stop()
  for(const job of jobs.values()){clearTimeout(job.timer);job.reject()}
  jobs.clear()
  if(wayland) input?.kill()
  else input?.stdin.end()
  input=null
  monitor?.kill()
  monitor=null
  channel('stop')
  update()
}
function negotiate(id,{sdp,audio,fps,maxBitrateMbps}){
  return new Promise((resolve,reject)=>{
    const index=++sequence
    const timer=setTimeout(()=>{jobs.delete(index);reject()},18000)
    jobs.set(index,{resolve,reject,timer})
    channel('offer',{index,id,sdp,audio,fps,maxBitrateMbps})
  })
}
function connect(address) {
  const url=new URL(address.includes('://')?address:'http://'+address)
  if (url.protocol!=='http:' || !network(url.hostname) || url.username || url.password ||
      url.pathname!=='/' || url.search || url.hash) throw Error('Enter a private IPv4 address and optional port.')
  if (!url.port) url.port='7575'
  const viewer=new BrowserWindow({width:1200,height:780,backgroundColor:'#101819',
    webPreferences:{partition:'persist:viewer',sandbox:true,contextIsolation:true,nodeIntegration:false}})
  const wc=viewer.webContents
  wc.session.setPermissionRequestHandler((_w,_p,cb)=>cb(false))
  wc.setWindowOpenHandler(()=>({action:'deny'}))
  for(const event of ['will-navigate','will-redirect'])
    wc.on(event,(e,next)=>{if(new URL(next).origin!==url.origin)e.preventDefault()})
  viewer.setMenuBarVisibility(false)
  viewer.loadURL(url.href).catch(()=>{viewer.close();channel('error','Could not reach that computer.')})
}
async function startInput(width,height){
  if(mac && !systemPreferences.isTrustedAccessibilityClient(true)) throw Error('Allow Accessibility in System Settings and retry.')
  const display=screen.getAllDisplays().find(d=>String(d.id)===sharingScreen)
  if(!wayland && !display)throw Error('Select a display again.')
  const python=(name,args)=>spawn('/usr/bin/python3',['-I',path.join(root,'helpers',name),...args.map(String)])
  let child
  if(mac)child=spawn(path.join(root,'helpers/mac-input'),[sharingScreen])
  else if(wayland)child=python('portal.py',[width,height])
  else{
    const {bounds,scaleFactor}=display
    child=python('x11.py',[width,height,Math.round(bounds.x*scaleFactor),Math.round(bounds.y*scaleFactor)])
  }
  input=child
  const message='Input unavailable. Check permissions or use view only.'
  child.stdin.on('error',()=>{})
  const failed=()=>{if(input===child){stop();channel('error',message)}}
  child.once('error',failed)
  child.once('exit',failed)
  if(wayland){
    await new Promise((resolve,reject)=>{
      const timeout=setTimeout(()=>reject(Error(message)),90000)
      const abort=()=>{clearTimeout(timeout);reject(Error(message))}
      child.once('exit',abort)
      child.once('error',abort)
      child.stdout.once('data',data=>{
        clearTimeout(timeout)
        if(data.toString().trim()==='ready') resolve()
        else abort()
      })
    })
    if(input!==child)throw Error(message)
  }
}
async function start(data){
  const {ip,password,control,audio,width,height}=data
  if (service || !addresses().some(a=>a.ip===ip)) throw Error('Refresh the network list and choose an address.')
  if(network(ip)==='lan' && password.length<12) throw Error('Use at least 12 characters for LAN access.')
  if(control) await startInput(width,height)
  const display={id:'screen',name:'Shared screen',primary:true,width,height,pixelWidth:width,pixelHeight:height}
  const instance=host({ip,password,display,devices,web,input:control,audio,platform:mac?'macos':'linux',
    offer:negotiate,disconnect:id=>{channel('disconnect',id);input?.stdin.write('{"reset":true}\n')},update})
  service=instance
  await new Promise((resolve,reject)=>{
    instance.server.once('error',reject)
    instance.server.listen(7575,ip,resolve)
  })
  if(service!==instance)return
  sharing='http://'+ip+':7575'
  update()
}
ipcMain.handle('command',async(e,cmd,data)=>{
  if(e.sender!==win.webContents || e.senderFrame!==win.webContents.mainFrame ||
     e.senderFrame.url!==pathToFileURL(panel).href) throw Error('Invalid caller')
  switch(cmd){
    case 'info':
      update()
      return {addresses:addresses(),wayland,mac,version:app.getVersion(),arch:process.arch,
        screens:screen.getAllDisplays().map(d=>({id:String(d.id),label:d.label||d.size.width+' × '+d.size.height}))}
    case 'viewer':return connect(data.trim())
    case 'select':selected=data;return
    case 'start':try{return await start(data)}catch(error){stop();throw error}
    case 'stop':stop();return
    case 'pair':service?.pair();return
    case 'cancel':service?.cancel();return
    case 'approve':service?.approve(data);persist();return
    case 'forget':stop();devices.splice(data,1);persist();return
    case 'answer':{
      const job=jobs.get(data.index)
      if(job){clearTimeout(job.timer);jobs.delete(data.index);data.sdp?job.resolve(data.sdp):job.reject()}
      return
    }
    case 'ended':service?.close(data);return
    case 'input':
      if(input && service?.accepts(data.id) && input.stdin.writableLength<65536)
        input.stdin.write(JSON.stringify(data.event)+'\n')
      return
    case 'sound':{
      if(mac || monitor) return
      const child=spawn('/usr/bin/parec',['--device=@DEFAULT_MONITOR@','--format=s16le','--channels=2','--rate=48000','--latency-msec=40'])
      monitor=child
      const fail=()=>{if(monitor===child){stop();channel('error','Audio capture failed. Install PulseAudio tools or turn sound off.')}}
      child.once('error',fail)
      child.once('exit',fail)
      child.stdout.on('data',chunk=>{if(child===monitor) channel('pcm',chunk)})
    }
  }
})
if(!app.requestSingleInstanceLock()) app.quit()
app.on('second-instance',()=>win?.show())
app.whenReady().then(()=>{
  win=new BrowserWindow({title:'LanRemote',width:850,height:780,minWidth:640,minHeight:600,
    backgroundColor:'#101718',webPreferences:{preload:path.join(__dirname,'preload.cjs'),
    sandbox:true,contextIsolation:true,nodeIntegration:false,backgroundThrottling:false}})
  win.webContents.setWindowOpenHandler(()=>({action:'deny'}))
  win.webContents.on('will-navigate',e=>e.preventDefault())
  win.webContents.on('render-process-gone',stop)
  win.webContents.on('did-start-navigation',()=>{if(service)stop()})
  powerMonitor.on('lock-screen',stop)
  powerMonitor.on('suspend',stop)
  win.on('closed',()=>{stop();app.quit()})
  win.setMenuBarVisibility(false)
  session.defaultSession.setDisplayMediaRequestHandler(async(req,callback)=>{
    if(!selected || req.frame!==win.webContents.mainFrame) return callback(null)
    const id=sharingScreen=selected
    selected=null
    try{
      const sources=await desktopCapturer.getSources({types:['screen'],thumbnailSize:{width:0,height:0}})
      const video=wayland?sources[0]:sources.find(s=>s.display_id===id) || (sources.length===1?sources[0]:null)
      if(!video)return callback(null)
      callback(req.audioRequested && mac ? {video,audio:'loopback'} : {video})
    } catch {callback(null)}
  })
  win.loadFile(panel)
  if(mac){
    tray=new Tray(nativeImage.createFromPath(path.join(web,'icon-180.png')).resize({width:18,height:18}))
    tray.setContextMenu(Menu.buildFromTemplate([{label:'Open LanRemote',click:()=>win.show()},
      {label:'Stop sharing',click:stop},{role:'quit'}]))
  }
  setInterval(()=>{if(sharing && !addresses().some(a=>sharing==='http://'+a.ip+':7575'))stop()},2000).unref()
})
