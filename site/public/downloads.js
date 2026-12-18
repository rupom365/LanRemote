export const link = file => 'https://github.com/rupom365/LanRemote/releases/download/v3.0.0/LanRemote-3.0.0-'+file
export const platforms = {
  windows:{name:'Windows',note:'Installer or portable ZIP. Unsigned builds.',builds:[
    ['windows-x64-setup.exe','x64 installer','465 KB'],['windows-x86-setup.exe','x86 installer','438 KB'],
    ['windows-x64.zip','x64 portable','576 KB'],['windows-x86.zip','x86 portable','536 KB']]},
  mac:{name:'macOS',note:'macOS 13 or later. Ad hoc signed, without Apple notarization.',builds:[
    ['mac-arm64.dmg','Apple Silicon','1.19 MB'],['mac-x64.dmg','Intel','1.22 MB']]},
  linux:{name:'Linux',note:'x64 only. Requires GTK 3, Python and GStreamer, including for AppImage.',builds:[
    ['linux-amd64.deb','Debian / Ubuntu','276 KB'],['linux-x86_64.rpm','Fedora','315 KB'],['linux-x86_64.AppImage','AppImage','1.22 MB']]},
  android:{name:'Android',note:'Android 8 or later. Use the signed universal APK for any supported phone.',builds:[
    ['android-universal.apk','Universal APK','1.68 MB'],['android-arm64-v8a.apk','arm64-v8a','1.68 MB'],
    ['android-armeabi-v7a.apk','armeabi-v7a','1.68 MB'],['android-x86_64.apk','x86_64','1.68 MB'],['android-x86.apk','x86','1.68 MB']]}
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
