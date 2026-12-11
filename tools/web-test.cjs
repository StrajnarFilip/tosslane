// End-to-end browser, service worker and JVM interop. Run after :desktop:installDist.
const assert=require('node:assert/strict')
const {spawn}=require('node:child_process')
const fs=require('node:fs'), path=require('node:path'), os=require('node:os')
const {randomBytes}=require('node:crypto')
const {chromium}=require('playwright')
const {setTimeout:delay}=require('node:timers/promises')
const base=process.env.WEB_URL || 'http://127.0.0.1:8712/'
const tmp=fs.mkdtempSync(path.join(os.tmpdir(),'tosslane-web-'))
const bytes=randomBytes(2141291)
const sample={name:'旅.txt',mimeType:'application/octet-stream',buffer:bytes}
const cleanups=[], faults=[], pages=[]
async function page(br) {
  const p=await br.newPage()
  pages.push(p)
  await p.context().grantPermissions(['local-network-access'],{origin:new URL(base).origin})
  p.on('requestfailed',r=>{ if(r.url().endsWith('/tosslane/v1')) console.error('LAN failure',r.failure()) })
  p.setDefaultTimeout(30000)
  p.on('pageerror',e=>{faults.push(e.message);console.error(e.message)})
  await p.goto(base)
  await p.getByText('Available offline',{exact:true}).waitFor()
  assert.match(await p.innerText('#number'),/^[0-9]{6}$/)
  return p
}
async function qrImage(p) {
  const c=p.locator('#content canvas')
  await c.waitFor()
  return {name:'qr.png',mimeType:'image/png',buffer:Buffer.from(await c.evaluate(el=>el.toDataURL().split(',')[1]),'base64')}
}
async function readQR(p,image) {
  await p.click('#paste')
  await p.setInputFiles('#qrImage',image)
}
async function saved(p) {
  await p.waitForSelector('#inbox')
  const download=p.waitForEvent('download')
  await p.click('#save')
  const result=await download
  assert.equal(result.suggestedFilename(),sample.name)
  assert(fs.readFileSync(await result.path()).equals(bytes))
  await p.click('#remove')
}
async function offline(p) {
  await p.click('#update')
  await p.getByText(/Offline copy refreshed/).waitFor()
  await p.context().setOffline(true)
  await p.reload()
  await p.getByText('Available offline',{exact:true}).waitFor()
  await p.click('#update')
  await p.getByText(/Could not refresh/).waitFor()
  await p.reload()
  await p.getByText('Available offline',{exact:true}).waitFor()
  const target=await p.evaluate(async()=>{
    const data=new FormData()
    data.set('files',new File(['offline share'],'Offline.txt',{type:'text/plain'}))
    await fetch('./receive',{method:'POST',body:data})
    // A fetch follows the SW redirect to its cached index response.
    // Reproduce the share-target navigation with the generated handoff key.
    const key=await new Promise((resolve,reject)=>{
      const db=indexedDB.open('tosslane-share')
      db.onerror=reject
      db.onsuccess=()=>{
        const keys=db.result.transaction('handoff').objectStore('handoff').getAllKeys()
        keys.onsuccess=()=>{resolve(keys.result[0]);db.result.close()}
      }
    })
    return new URL('?share='+key,location.href).href
  })
  assert.match(target,/\?share=[0-9a-f-]{36}$/)
  await p.goto(target)
  await p.getByText('Offline.txt',{exact:true}).waitFor()
  assert.equal(p.url(),base)
  await p.click('#clear')
  await p.goto(target)
  await p.getByText('Available offline',{exact:true}).waitFor()
  assert(!await p.isVisible('#preview'))
  await p.context().setOffline(false)
  console.log('PASS offline Web Share Target hand-off consumed once')
  console.log('PASS refreshed and reopened offline after failed update')
}
async function browsers(a,b) {
  await a.setInputFiles('#files',sample)
  await a.click('#show')
  await readQR(b,await qrImage(a))
  const reply=await qrImage(b)
  await a.getByText('Enter reply',{exact:true}).click()
  await a.setInputFiles('#qrImage',reply)
  await b.getByText('Accept',{exact:true}).click()
  await saved(b)
  await a.getByText(/Verified by/).waitFor()
  console.log('PASS QR and WebRTC with a multi-chunk file')
  await b.click('#text')
  await b.fill('#content textarea','ž 🚀 meet here')
  await b.getByText('Use text',{exact:true}).click()
  await b.click('#send')
  await a.getByText('Accept',{exact:true}).click()
  await a.getByText('ž 🚀 meet here',{exact:true}).waitFor()
  assert(await a.isVisible('#copy'))
  await a.click('#remove')
  await b.getByText(/Verified by/).waitFor()
  await a.click('#disconnect')
  console.log('PASS reverse-direction clipboard preview')
}
async function cli(p,sends) {
  const dest=path.join(tmp,'output')
  const input=path.join(tmp,sample.name)
  const qr=path.join(tmp,sends?'send.png':'get.png')
  fs.writeFileSync(input,bytes)
  const proc=spawn('tools/tosslane',['web',qr,...(sends?[input]:[])],{
    env:{...process.env,TOSSLANE_HOME:path.join(tmp,'profile'),TOSSLANE_LOOPBACK:'1',TOSSLANE_DOWNLOADS:dest}
  })
  cleanups.push(()=>proc.kill())
  const exit=new Promise(resolve=>proc.on('exit',resolve))
  proc.stderr.on('data',b=>console.error(b.toString().slice(0,250)))
  let ready=false
  proc.stdout.on('data',b=>{if(b.toString().includes('Web pairing ready')) ready=true})
  proc.stdin.end('o\n')
  for(let i=0;i<150 && !ready;i++) await delay(100)
  assert(ready)
  if(!sends) await p.setInputFiles('#files',sample)
  await readQR(p,qr)
  if(sends) {
    await p.getByText('Accept',{exact:true}).click()
    await saved(p)
  } else {
    await p.getByText(/Verified by/).waitFor()
    assert(fs.readFileSync(path.join(dest,sample.name)).equals(bytes))
  }
  assert.equal(await Promise.race([exit,delay(3000).then(()=>-1)]),0)
  assert(!fs.existsSync(qr))
  console.log('PASS AES-GCM QR '+(sends?'JVM to browser':'browser to JVM'))
}
async function validation(p) {
  const values=await p.evaluate(async()=>{
    const {Receiver,prepare,selection,sanitized}=await import('./files.js')
    const {readCode}=await import('./links.js')
    const m=await prepare(selection([new File(['abc'],'a')]),()=>{})
    const rejected=fn=>{try {fn(); return false} catch {return true}}
    const evil=['../x','/root','a\\b','C:\\file','con.txt','..','a.','\u202efile']
    const r=new Receiver(m)
    return [
      ...evil.map(path=>rejected(()=>new Receiver({...m,items:[{...m.items[0],path}]}))),
      rejected(()=>new Receiver({...m,items:[...m.items,...m.items]})),
      rejected(()=>r.add({op:'chunk',index:0,data:btoa('abd')})),
      rejected(()=>readCode(JSON.stringify({web:1,number:'123456',key:'0'.repeat(64),ips:['8.8.8.8'],port:80,expires:Date.now()+5000}))),
      sanitized('<b onclick="alert(1)">A</b><img src="https://example.com"><script>alert(1)</script>')==='<b>A</b>'
    ]
  })
  assert(values.every(Boolean))
  const zip=await p.evaluate(async()=>{
    const {Receiver,prepare,selection,download}=await import('./files.js')
    const file=new File([''],'nothing')
    Object.defineProperty(file,'webkitRelativePath',{value:'旅/empty/nothing'})
    const m=await prepare(selection([file]),()=>{})
    const [name,blob]=await download(await new Receiver(m).finish())
    return [name,...Object.keys(fflate.unzipSync(new Uint8Array(await blob.arrayBuffer())))]
  })
  assert.deepEqual(zip,['TossLane.zip','旅/','旅/empty/','旅/empty/nothing'])
  console.log('PASS nested folder, empty file and Unicode ZIP export')
  console.log('PASS malicious paths, collisions, corruption, public IP rejection and HTML sanitization')
}
;(async()=>{
  const br=await chromium.launch({executablePath:process.env.CHROME || undefined,args:['--no-sandbox','--disable-dev-shm-usage']})
  try {
    const [a,b]=await Promise.all([page(br),page(br)])
    await validation(a)
    await offline(b)
    await browsers(a,b)
    const c=await page(br)
    await cli(c,false)
    await cli(c,true)
    assert.deepEqual(faults,[])
  } catch(e) {
    for(const p of pages) console.error((await p.innerText('body')).slice(-550))
    throw e
  } finally {
    cleanups.forEach(fn=>fn())
    await br.close()
    fs.rmSync(tmp,{force:true,recursive:true})
  }
})().catch(e=>{console.error(e);process.exitCode=1})
