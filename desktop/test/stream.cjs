// Run only in an isolated Xvfb session on the Linux CI runner.
const {app,BrowserWindow}=require('electron')
const {setTimeout:delay}=require('node:timers/promises')
const {randomBytes}=require('node:crypto')
if(process.env.GITHUB_ACTIONS!=='true'||process.platform!=='linux')throw Error('CI only')
require('../main.cjs')
async function until(fn,message){
  for(let i=0;i<80;i++){
    const value=await fn()
    if(value)return value
    await delay(250)
  }
  throw Error(message)
}
app.whenReady().then(async()=>{
  const panel=BrowserWindow.getAllWindows()[0]
  const run=code=>panel.webContents.executeJavaScript(code,true)
  await until(()=>run('!!document.querySelector("#ip option")'),'No private adapter')
  const password=randomBytes(24).toString('hex')
  await run('document.querySelector("#control").checked=true;document.querySelector("#sound").checked=true')
  await run('document.querySelector("#password").value="'+password+'";document.querySelector("#start").click()')
  await until(async()=>{
    const error=await run('document.querySelector("#error").textContent')
    if(error)throw Error(error)
    return run('!document.querySelector("#live").hidden')
  },'Screen sharing failed')
  await run('desktop.command("viewer",document.querySelector("#address").textContent)')
  const viewer=await until(()=>BrowserWindow.getAllWindows().find(w=>w!==panel),'No viewer')
  const client=code=>viewer.webContents.executeJavaScript(code,true)
  await until(()=>client('document.querySelector("#authForm")?.hidden===false'),'No sign-in form')
  await client('document.querySelector("#password").value="'+password+'";document.querySelector("#authSubmit").click()')
  await until(()=>client('document.querySelector("video")?.videoWidth>0'),'No decoded video')
  await until(()=>client('document.querySelector("audio")?.srcObject?.getAudioTracks()[0]?.muted===false'),'Missing audio stream')
  console.log('X11 capture, password login, WebRTC, audio transport and video decoding passed')
  await run('desktop.command("stop")')
  app.exit(0)
}).catch(e=>{console.error(e.message);app.exit(1)})
