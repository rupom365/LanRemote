export const platforms = {
  windows:{name:'Windows',note:'Installer or portable ZIP. Unsigned builds.',builds:[
    ['windows-x64-setup.exe','x64 installer'],['windows-x86-setup.exe','x86 installer'],
    ['windows-x64.zip','x64 portable'],['windows-x86.zip','x86 portable']]},
  mac:{name:'macOS',note:'macOS 13 or later. Ad hoc signed, without Apple notarization.',builds:[
    ['mac-arm64.dmg','Apple Silicon'],['mac-x64.dmg','Intel']]},
  linux:{name:'Linux',note:'x64 only. Requires GTK 3, Python and GStreamer, including for AppImage.',builds:[
    ['linux-amd64.deb','Debian / Ubuntu'],['linux-x86_64.rpm','Fedora'],['linux-x86_64.AppImage','AppImage']]},
  android:{name:'Android',note:'Android 8 or later. Use the signed universal APK for any supported phone.',builds:[
    ['android-universal.apk','Universal APK'],['android-arm64-v8a.apk','arm64-v8a'],
    ['android-armeabi-v7a.apk','armeabi-v7a'],['android-x86_64.apk','x86_64'],['android-x86.apk','x86']]}
}

// Prefer the universal APK and avoid guessing a Mac processor from a masked user agent.
export function detect({ua='',platform='',touch=0,architecture='',bitness='',wow64=false}) {
  const agent = platform+' '+ua
  if (/iPhone|iPad|iPod/i.test(agent) || (/Mac/i.test(platform) && touch>1)) return ['browser']
  if (/Android/i.test(agent)) return ['android',0]
  if (/CrOS|Chrome OS/i.test(agent)) return ['browser']
  if (/Windows|Win32|Win64/i.test(agent)) {
    if (wow64 || /Win64|WOW64|x64|amd64|arm64/i.test(agent) || bitness==='64') return ['windows',0]
    if (bitness==='32' || /i[3-6]86|Windows NT [\d.]+; x86\b/i.test(ua)) return ['windows',1]
    return ['windows']
  }
  if (/Mac/i.test(agent)) {
    if (architecture==='arm'||/arm64|aarch64/i.test(agent)) return ['mac',0]
    if (architecture==='x86') return ['mac',1]
    return ['mac']
  }
  if (/Linux|Ubuntu|Fedora/i.test(agent)) {
    if (/arm|aarch|i[3-6]86/i.test(agent) || architecture==='arm' || bitness==='32') return ['browser']
    if (/x86_64|amd64/i.test(agent) || (architecture==='x86' && bitness==='64'))
      return ['linux', /Ubuntu|Debian/i.test(agent)?0:/Fedora/i.test(agent)?1:2]
    return ['linux']
  }
  return []
}

export const repo='https://github.com/rupom365/LanRemote'
export const latest=repo+'/releases/latest'
export const packages=Object.values(platforms).flatMap(p=>p.builds.map(([file])=>file))
export const stable=v=>typeof v==='string' && /^[0-9]{1,6}[.][0-9]{1,6}[.][0-9]{1,6}$/.test(v)
export function link(file,version) {
  if (!stable(version) || !packages.includes(file)) return latest
  return repo+'/releases/download/v'+version+'/LanRemote-'+version+'-'+file
}
export function size(bytes) {
  if (!Number.isSafeInteger(bytes) || bytes<=0) return ''
  return bytes<1000000 ? Math.round(bytes/1000)+' KB' : (bytes/1000000).toFixed(2)+' MB'
}
