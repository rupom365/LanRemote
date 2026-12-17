const {contextBridge,ipcRenderer}=require('electron')
contextBridge.exposeInMainWorld('desktop',{
  command:(cmd,data)=>ipcRenderer.invoke('command',cmd,data),
  events:callback=>ipcRenderer.on('event',(_,type,data)=>callback(type,data))
})
