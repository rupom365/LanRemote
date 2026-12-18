import { detect, platforms, link } from './downloads.js'

const menu = document.querySelector('#menu')
const nav = document.querySelector('#nav')
function toggle(open) {
  menu.setAttribute('aria-expanded', String(open))
  nav.classList.toggle('open', open)
}
menu.onclick = () => toggle(!nav.classList.contains('open'))
document.addEventListener('click', e => { if (!menu.contains(e.target)) toggle(false) })
document.addEventListener('keydown', e => {
  if (e.key === 'Escape' && nav.classList.contains('open')) { toggle(false); menu.focus() }
})

function icon(id) {
  return '<svg aria-hidden="true"><use href="#' + id + '"/></svg>'
}
const choices = new Map()
for (const [id, {name, note, builds}] of Object.entries(platforms)) {
  const row = document.createElement('div')
  row.className = 'pkg'
  row.id = id + '-packages'
  row.innerHTML = '<div class="pkgTitle">'+icon(id)+'<h3>'+name+'</h3></div><p>'+note+'</p>'+
      '<select aria-label="'+name+' package"></select><a class="get">'+icon('download')+'Download</a>'
  const select = row.querySelector('select')
  const download = row.querySelector('a')
  for (const [suffix, label, size] of builds) select.add(new Option(label+' · '+size,suffix))
  function update() {
    download.href = link(select.value)
    download.setAttribute('aria-label','Download '+name+' '+select.selectedOptions[0].textContent)
  }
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
  const [suffix, type, size] = builds[index]
  primary.href = link(suffix)
  primary.innerHTML = icon(os)+'Download for '+name
  hint.textContent = type+' · '+size+' · GitHub access required'
}
const signals = {ua:navigator.userAgent, platform:navigator.userAgentData?.platform || navigator.platform,
  touch:navigator.maxTouchPoints}
recommend(signals)
navigator.userAgentData?.getHighEntropyValues?.(['architecture','bitness','wow64'])
  .then(data => recommend({...signals,...data})).catch(()=>{})
