importScripts('./assets.js')
const scope=self.registration.scope
const prefix='tosslane-web:'+scope+':'
const cacheName=prefix+VERSION
const url=file=>new URL(file,scope).href
async function refresh() {
  // Verify the complete candidate before touching the last usable offline copy.
  const files=await Promise.all(Object.entries(ASSETS).map(async ([name,expected])=>{
    const response=await fetch(url(name),{cache:'no-store',credentials:'omit',redirect:'error'})
    if(!response.ok) throw Error('HTTP '+response.status)
    const hash=await crypto.subtle.digest('SHA-256',await response.clone().arrayBuffer())
    const actual=Array.from(new Uint8Array(hash),b=>b.toString(16).padStart(2,'0')).join('')
    if(expected!==actual) throw Error('Update incomplete')
    return [name,response]
  }))
  const cache=await caches.open(cacheName)
  for (const [name,response] of files) await cache.put(url(name),response)
}
self.addEventListener('install',event=>event.waitUntil(refresh()))
self.addEventListener('activate',event=>event.waitUntil((async()=>{
  await self.clients.claim()
  for(const key of await caches.keys()) if(key.startsWith(prefix) && key!==cacheName) await caches.delete(key)
})()))
self.addEventListener('message',event=>{
  if(event.data==='activate') event.waitUntil(self.skipWaiting())
  if(event.data==='version') event.ports[0].postMessage(VERSION)
  if(event.data==='refresh') event.waitUntil(refresh().then(()=>event.ports[0].postMessage(true),()=>event.ports[0].postMessage(false)))
})
self.addEventListener('fetch',event=>{
  const req=event.request
  if(!req.url.startsWith(scope)) return
  if(req.method==='POST' && req.url===url('receive')) {
    event.respondWith(acceptShare(req).catch(()=>Response.redirect(url('?share=failed'),303)))
    return
  }
  if(req.method!=='GET') return
  const path=req.url.slice(scope.length).split('?')[0] || 'index.html'
  if(!Object.hasOwn(ASSETS,path)) return
  event.respondWith(caches.open(cacheName).then(async c=>await c.match(url(path)) || fetch(req)))
})
// Keep the pending OS hand-off local. Only an unguessable lookup key navigates.
async function acceptShare(req) {
  const data=await req.formData()
  const files=data.getAll('files').filter(f=>f instanceof File)
  if(files.length>4096 || files.reduce((n,f)=>n+f.size,0)>268435456) throw Error()
  const text=['title','text','url'].map(k=>data.get(k)).filter(v=>typeof v==='string' && v).join('\n')
  if(text.length>2097152 || (!files.length && !text)) throw Error()
  const key=crypto.randomUUID()
  const db=await openShares()
  await new Promise((resolve,reject)=>{
    const tx=db.transaction('handoff','readwrite'), store=tx.objectStore('handoff')
    store.clear()
    store.put({files,text,created:Date.now()},key)
    tx.oncomplete=resolve
    tx.onabort=reject
  })
  db.close()
  return Response.redirect(url('?share='+key),303)
}
function openShares() {
  return new Promise((resolve,reject)=>{
    const r=indexedDB.open('tosslane-share',1)
    r.onupgradeneeded=()=>r.result.createObjectStore('handoff')
    r.onsuccess=()=>resolve(r.result)
    r.onerror=reject
  })
}
