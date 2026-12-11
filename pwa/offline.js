const el=id=>document.getElementById(id)
function message(worker,op) {
  const channel=new MessageChannel()
  return new Promise((resolve,reject)=>{
    const timer=setTimeout(()=>reject(Error('Update timed out.')),45000)
    channel.port1.onmessage=e=>{clearTimeout(timer); resolve(e.data)}
    worker.postMessage(op,[channel.port2])
  })
}
export async function offline(notice,busy) {
  const status=el('offline'), refresh=el('update')
  let prompt
  window.addEventListener('beforeinstallprompt',e=>{
    e.preventDefault()
    prompt=e
    el('install').hidden=false
  })
  el('install').onclick=async()=>{
    if(prompt) await prompt.prompt()
    el('install').hidden=true
    prompt=null
  }
  if(!('serviceWorker' in navigator)) {
    status.textContent='Offline mode unavailable in this browser'
    refresh.disabled=true
    return
  }
  let reg
  async function ready() {
    const version=await message(reg.active,'version')
    status.textContent='Available offline'
    status.className='ready'
    el('version').textContent='Version '+version.slice(0,7)
  }
  async function register() {
    reg=await navigator.serviceWorker.register('./sw.js',{scope:'./',updateViaCache:'none'})
    if(!reg.active && reg.installing) await installed(reg.installing)
    reg=await navigator.serviceWorker.ready
    await ready()
  }
  function installed(w) {
    return new Promise((resolve,reject)=>{
      const test=()=>{
        if(w.state==='redundant') reject(Error('Update incomplete.'))
        if(['installed','activating','activated'].includes(w.state)) resolve()
      }
      w.addEventListener('statechange',test)
      test()
    })
  }
  refresh.onclick=async()=>{
    if(busy()) return notice('Finish the exchange and save any received items before refreshing.')
    refresh.disabled=true
    status.textContent='Checking for updates…'
    try {
      if(!reg?.active) await register()
      await reg.update()
      if(reg.installing) await installed(reg.installing)
      if(reg.waiting) {
        if(busy()) return notice('New version ready. Refresh after this exchange.')
        navigator.serviceWorker.addEventListener('controllerchange',()=>{
          if(!busy()) location.reload()
          else notice('New version saved. Reopen after this exchange.')
        },{once:true})
        reg.waiting.postMessage('activate')
        return
      }
      if(!await message(reg.active,'refresh')) throw Error()
      await ready()
      notice('Offline copy refreshed. You have the latest version.')
    } catch {
      status.textContent=reg?.active?'Using saved offline copy':'Offline copy unavailable'
      notice('Could not refresh. Check your internet connection and try again.',true)
    } finally { refresh.disabled=false }
  }
  try {
    await register()
    if(reg.waiting) notice('An update is ready. Tap Refresh offline app to use it.')
  } catch {
    status.textContent='Could not save offline copy'
    notice('Open this page online and tap Refresh offline app to try again.',true)
  }
}
export async function shared() {
  const key=new URL(location.href).searchParams.get('share')
  if(!key) return
  history.replaceState(null,'',location.pathname)
  if(key==='failed') throw Error('Share failed. Choose up to 256 MB here instead.')
  return new Promise((resolve,reject)=>{
    const r=indexedDB.open('tosslane-share',1)
    r.onupgradeneeded=()=>r.result.createObjectStore('handoff')
    r.onerror=reject
    r.onsuccess=()=>{
      const db=r.result, tx=db.transaction('handoff','readwrite')
      const store=tx.objectStore('handoff'), item=store.get(key)
      store.delete(key)
      tx.oncomplete=()=>{db.close(); resolve(item.result)}
      tx.onabort=reject
    }
  })
}
