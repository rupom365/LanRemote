import { detect, platforms, link, repo, stable, size } from './downloads.js'

import './nav.js'

function icon(id) {
  return '<svg aria-hidden="true"><use href="#' + id + '"/></svg>'
}
const choices = new Map()
const refresh = []
let version, sizes = {}
function description([suffix,label]) {
  return [label, size(sizes[suffix])].filter(Boolean).join(' · ')
}
for (const [id, {name, note, builds}] of Object.entries(platforms)) {
  const row = document.createElement('div')
  row.className = 'pkg'
  row.id = id + '-packages'
  row.innerHTML = '<div class="pkgTitle">'+icon(id)+'<h3>'+name+'</h3></div><p>'+note+'</p>'+
      '<select aria-label="'+name+' package"></select><a class="get">'+icon('download')+'Download</a>'
  const select = row.querySelector('select')
  const download = row.querySelector('a')
  for (const build of builds) select.add(new Option(description(build),build[0]))
  function update() {
    download.href = link(select.value,version)
    download.setAttribute('aria-label','Download '+name+' '+select.selectedOptions[0].textContent)
  }
  refresh.push(()=>{
    builds.forEach((build,i)=>{select.options[i].textContent=description(build)})
    update()
  })
  select.onchange = update
  let touched = false
  select.addEventListener('input', () => { touched = true })
  choices.set(id, index => { if (!touched) {select.selectedIndex=index;update()} })
  update()
  document.querySelector('#packages').append(row)
}

const primary = document.querySelector('#recommended')
const hint = document.querySelector('#hint')
function recommend(signals) {
  const [os, index] = detect(signals)
  if (!os) return
  if (os === 'browser') {
    primary.href = '#setup'
    primary.innerHTML = 'Connect in your browser →'
    hint.textContent = 'Use the address shown on your computer.'
    return
  }
  const {name, builds} = platforms[os]
  if (index === undefined) {
    primary.href = '#'+os+'-packages'
    primary.innerHTML = icon(os)+'Choose your '+name+' build'
    hint.textContent = 'Select your processor below.'
    return
  }
  choices.get(os)(index)
  const [suffix] = builds[index]
  primary.href = link(suffix,version)
  primary.innerHTML = icon(os)+'Download for '+name
  hint.textContent = version ? description(builds[index])+' · GitHub' : 'View the latest release on GitHub'
}
const signals = {ua:navigator.userAgent, platform:navigator.userAgentData?.platform || navigator.platform,
  touch:navigator.maxTouchPoints}
recommend(signals)
navigator.userAgentData?.getHighEntropyValues?.(['architecture','bitness','wow64'])
  .then(data => recommend(Object.assign(signals,data))).catch(()=>{})

async function currentRelease() {
  const res=await fetch('/api/release',{cache:'no-cache'})
  if (!res.ok) throw Error('Release unavailable')
  const data=await res.json()
  if (!stable(data.version)) throw Error('Invalid version')
  version=data.version
  sizes=data.sizes||{}
  const notes=document.querySelector('.version')
  notes.href=repo+'/releases/tag/v'+version
  notes.querySelector('b').textContent='v'+version
  document.querySelector('#downloads .eyebrow').textContent='Downloads · v'+version
  document.querySelector('#sums').href=repo+'/releases/download/v'+version+'/SHA256SUMS.txt'
  refresh.forEach(fn=>fn())
  recommend(signals)
}
currentRelease().catch(()=>{
  document.querySelector('#release-info').textContent='Could not load the package list. Download buttons will open the latest release on GitHub.'
})
