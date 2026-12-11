import {$,notice,dialog,element,close,help,textEditor,confirmOffer,showCode,chooseLink,scanCode} from './controls.js'
import {MAX,check,bytes,selection,prepare,outgoing,Receiver,download,sanitized,textOnly,delay} from './files.js'
import {nativeLink,BrowserPeer} from './links.js'
import {offline,shared} from './offline.js'

let number,selected,peer,pairing,received,active
function rotate() {
  if(peer || pairing || active || $('modal').open) return
  number=String(crypto.getRandomValues(new Uint32Array(1))[0]%1000000).padStart(6,'0')
  $('number').textContent=number
}
rotate()
setInterval(rotate,600000)
const initialHint=$('hint').cloneNode(true)
function render() {
  $('connectTitle').textContent=peer?'Connected to '+peer.number:'Connect a device'
  if(peer) $('hint').textContent=(peer.ble?'Bluetooth · up to 32 KB':'Encrypted local connection')+
    (selected || active?'':' · Choose something to send.')
  else $('hint').replaceChildren(...initialHint.cloneNode(true).childNodes)
  $('disconnect').hidden=!peer || !!active
  $('pairActions').hidden=$('paste').hidden=!!peer || !!active
  $('send').hidden=!peer || !selected || !!active
  $('transfer').hidden=!active
  $('inbox').hidden=!received
  $('preview').hidden=$('clear').hidden=!selected
  $('dropTitle').textContent=selected?'Choose other files':'Choose files or drop them here'
  $('dropNote').textContent=selected?selected.entries.length+(selected.entries.length===1?' item · ':' items · ')+bytes(selected.size):'Photos, videos, documents and more'
  $('preview').textContent=selected?.preview || selected?.entries.map(e=>e.path).join('\n') || ''
  for(const b of $('select').querySelectorAll('button')) b.disabled=!!active
}
function select(files,kind,preview) {
  try {
    check(!active,'Finish the current exchange first.')
    const s=selection(files,kind)
    if(preview) s.preview=preview.slice(0,1600)
    selected=s
    $('notice').hidden=true
    render()
  } catch(e) { notice(e.message,true) }
}
function plain(text) {
  select([new File([text],'Clipboard.txt',{type:'text/plain'})],'TEXT',text)
}
$('help').onclick=help
$('text').onclick=()=>textEditor(plain)
$('drop').onclick=()=>$('files').click()
$('folder').hidden=!('webkitdirectory' in $('tree'))
$('folder').onclick=()=>$('tree').click()
for(const el of [$('files'),$('tree')]) el.onchange=()=>{
  if(el.files.length) select(el.files)
  el.value=''
}
$('clear').onclick=()=>{ selected=null;render() }
window.ondragover=e=>{e.preventDefault();$('drop').classList.add('drag')}
window.ondragleave=()=>$('drop').classList.remove('drag')
window.ondrop=e=>{
  e.preventDefault()
  $('drop').classList.remove('drag')
  if([...e.dataTransfer.items].some(i=>i.webkitGetAsEntry?.()?.isDirectory))
    return notice('Choose Folder to send a directory.',true)
  if(e.dataTransfer.files.length) select(e.dataTransfer.files)
}
window.onpaste=e=>{
  if($('modal').open || active) return
  const data=e.clipboardData
  if(data.files.length) select(data.files,'REFERENCES')
  else if(data.getData('text/html')) rich(data.getData('text/html'))
  else if(data.getData('text/plain')) plain(data.getData('text/plain'))
}
function rich(value) {
  const clean=sanitized(value)
  select([new File([clean],'Clipboard.html',{type:'text/html'})],'HTML',textOnly(clean))
}
$('clipboard').onclick=async()=>{
  try {
    if(!navigator.clipboard.read) return plain(await navigator.clipboard.readText())
    const [item]=await navigator.clipboard.read()
    if(item.types.includes('image/png')) select([new File([await item.getType('image/png')],'Clipboard.png',{type:'image/png'})],'IMAGE')
    else if(item.types.includes('text/html')) rich(await (await item.getType('text/html')).text())
    else plain(await (await item.getType('text/plain')).text())
  } catch { textEditor(plain) }
}
function release(cancel=false) {
  const old=peer
  peer=null
  if(cancel) old?.cancel()
  else old?.close()
  if(active?.decision) close(true)
  active=null
  render()
}
function receivedUI(item) {
  received=item
  const {kind,items}=item.manifest
  const clip=['TEXT','HTML','IMAGE'].includes(kind)
  $('result').textContent='Verified · '+bytes(item.total)+(clip?' · Save or copy before closing this page.':' · Save before closing this page.')
  $('downloads').textContent=items.map(e=>e.path).join('\n')
  if(kind==='TEXT' || kind==='HTML') item.files[0].blob.text().then(t=>{
    if(received===item) $('downloads').textContent=(kind==='HTML'?textOnly(t):t).slice(0,1600)
  })
  $('copy').hidden=!clip || !navigator.clipboard
  $('save').lastChild.textContent=items.length>1 || items[0].directory?'Save ZIP':'Save'
  render()
  $('inbox').scrollIntoView({block:'nearest'})
}
$('remove').onclick=()=>{received=null;render()}
$('save').onclick=async()=>{
  try {
    const [name,blob]=await download(received)
    const anchor=document.createElement('a')
    anchor.download=name
    anchor.href=URL.createObjectURL(blob)
    anchor.click()
    setTimeout(()=>URL.revokeObjectURL(anchor.href),60000)
  } catch { notice('Failed to prepare the download. Try again with more free space.',true) }
}
$('copy').onclick=async()=>{
  const item=received, blob=item.files[0].blob
  try {
    if(item.manifest.kind==='IMAGE') {
      const bitmap=await createImageBitmap(blob)
      const c=document.createElement('canvas')
      c.width=bitmap.width;c.height=bitmap.height
      c.getContext('2d').drawImage(bitmap,0,0)
      bitmap.close()
      const png=await new Promise(r=>c.toBlob(r))
      await navigator.clipboard.write([new ClipboardItem({'image/png':png})])
    } else if(item.manifest.kind==='HTML') {
      const clean=sanitized(await blob.text()), text=textOnly(clean)
      if(window.ClipboardItem) await navigator.clipboard.write([new ClipboardItem({
        'text/html':new Blob([clean],{type:'text/html'}),'text/plain':new Blob([text],{type:'text/plain'})})])
      else await navigator.clipboard.writeText(text)
    } else await navigator.clipboard.writeText(await blob.text())
    notice('Copied to your clipboard.')
  } catch {notice('Allow clipboard access, or choose Save.',true)}
}
function begin(direction,total) {
  check(!active,'Another exchange is active.')
  const job=active={direction,total,start:performance.now(),paused:false}
  $('notice').hidden=true
  $('pause').textContent='Pause'
  $('pause').disabled=false
  $('progress').value=0
  $('stats').textContent=bytes(total)
  $('phase').textContent=direction==='send'?'Preparing':'Review offer'
  render()
  $('transfer').scrollIntoView({block:'nearest'})
  return job
}
async function progress(job,phase,n) {
  while(job.paused && job===active) await delay(150)
  check(active===job,'Cancelled.')
  const rate=n*1000/Math.max(1,performance.now()-job.start)
  $('phase').textContent=phase
  $('progress').value=n/Math.max(1,job.total)
  $('stats').textContent=bytes(n)+' of '+bytes(job.total)+(rate?' · '+bytes(rate)+'/s · '+Math.ceil((job.total-n)/rate)+'s left':'')
}
$('pause').onclick=()=>{
  active.paused=!active.paused
  $('pause').textContent=active.paused?'Resume':'Pause'
  if(active.paused) $('phase').textContent='Paused · resume within 3 minutes'
}
$('cancel').onclick=$('disconnect').onclick=()=>{
  const message=active?'Transfer cancelled.':'Disconnected.'
  release(true)
  notice(message)
}
async function authorize(m,p) {
  check(!received,'Save and dismiss the previous item first.')
  const receiver=new Receiver(m,p.ble?32768:MAX)
  const job=begin('receive',receiver.total)
  job.receiver=receiver
  job.decision=true
  const ok=await confirmOffer(p.number,m,bytes(receiver.total))
  job.decision=false
  check(active===job && ok,'Offer declined.')
  job.start=performance.now()
  await progress(job,'Receiving',0)
  return job
}
async function verify(job) {
  $('pause').disabled=true
  await progress(job,'Verifying',job.total)
  const item=await job.receiver.finish()
  check(job===active,'Cancelled.')
  active=null
  receivedUI(item)
}
// Browser clients push chunks in both directions. An installed sender waits for reads.
async function request(msg) {
  if(msg.op==='offer') {
    check(!active,'Already exchanging an item.')
    try { await authorize(msg.manifest,peer) }
    catch(e) {active=null;render();throw e}
    return {op:'ok'}
  }
  const job=active
  check(job?.direction==='receive' && !job.decision)
  try {
    if(msg.op==='chunk') {
      job.receiver.add(msg)
      await progress(job,'Receiving',job.receiver.done)
      return {op:'ok'}
    }
    check(msg.op==='finish')
    await verify(job)
    return {op:'verified'}
  } catch(e) {active=null;render();notice(e.message,true);throw e}
}
async function pull(p,m) {
  const job=await authorize(m,p), rx=job.receiver
  while(rx.index<rx.layout.length) {
    rx.add(await p.call({op:'read',index:rx.index}))
    await progress(job,'Receiving',rx.done)
  }
  await verify(job)
  check((await p.call({op:'verified'})).op==='ok')
  release()
}
async function send() {
  const p=peer, s=selected
  if(!p || !s || active) return
  const job=begin('send',s.size)
  try {
    const m=await prepare(s,n=>progress(job,'Preparing',n),p.ble?32768:MAX)
    await progress(job,'Waiting for '+p.number,0)
    check((await p.call({op:'offer',manifest:m})).op==='ok')
    job.start=performance.now()
    let done=0
    for await(const {length,...chunk} of outgoing(s,m)) {
      await progress(job,'Sending',done)
      check((await p.call(chunk)).op==='ok')
      done+=length
    }
    await progress(job,'Verifying',done)
    check((await p.call({op:'finish'})).op==='verified')
    if(job!==active) return
    active=null
    selected=null
    notice('Verified by '+p.number+' · '+bytes(s.size))
    if(p.native) release()
    else render()
  } catch(e) {
    if(active!==job) return
    active=null
    if(p.native || p.stopped) release(true)
    render()
    notice(e.name==='TypeError'?'Connection interrupted. Pair again and retry.':e.message || 'Transfer failed. Pair again.',true)
  }
}
$('send').onclick=send
function resetPair() {
  pairing?.close?.()
  pairing=null
}
function fail(e) {
  resetPair()
  close()
  notice(e.message || 'Could not connect. Try a fresh code.',true)
}
async function connectNative(ticket,ble) {
  const attempt=pairing={}
  dialog('Connecting to '+ticket.number,resetPair).append(element('p',ble?'Choose the nearby Android device.':'Allow access to the local network when prompted.'))
  let p
  try {
    p=await nativeLink(ticket,ble)
    if(attempt!==pairing) return p.close()
    attempt.close=p.close
    const reply=await p.call({op:'hello',alias:number})
    if(attempt!==pairing) return p.cancel()
    check(reply.alias===p.number && ['ready','offer'].includes(reply.op))
    pairing=null;close();peer=p;render()
    if(reply.op==='offer') await pull(p,reply.manifest)
    else if(selected) await send()
    else notice('Connected to '+p.number+'. Choose a file or clipboard item within three minutes.')
  } catch(e) {
    if(p && p===peer) { release(true);notice(e.message,true) }
    else if(attempt===pairing) {
      if(!ble && ticket.ble && navigator.bluetooth) {
        resetPair()
        chooseLink(ticket,b=>connectNative(ticket,b),resetPair)
        $('content').prepend(element('p','Network unavailable. Check permission or try Bluetooth.'))
      } else fail(e)
    }
  }
}
async function browser(ticket) {
  try {
    dialog('Preparing connection',resetPair).append(element('p','Finding a local route…'))
    if(ticket?.type==='answer') {
      check(pairing?.session===ticket.session,'Reply does not match this code. Start again.')
      await pairing.code(ticket)
      return
    }
    const p=pairing=new BrowserPeer(number,ticket,connected=>{
      if(pairing!==connected) return connected.close()
      peer=connected;pairing=null
      close();render()
      notice('Connected to '+peer.number+'.')
      if(selected) send()
    },request,(dead,reason)=>{
      if(pairing===dead) fail(Error(reason))
      else if(peer===dead) {release();notice(reason,true)}
    })
    const message=await p.code(ticket)
    if(pairing===p) showCode(message,!!ticket,resetPair,camera=>scan(camera,true))
  } catch(e) {fail(e)}
}
function scan(camera,reply=false) {
  scanCode(camera,reply,ticket=>{
    if(!ticket.web) return browser(ticket)
    if(ticket.ble && (navigator.bluetooth || !ticket.ips.length)) chooseLink(ticket,b=>connectNative(ticket,b),resetPair)
    else connectNative(ticket,false)
  },resetPair)
}
$('show').onclick=()=>browser()
$('scan').onclick=()=>scan(true)
$('paste').onclick=()=>scan(false)
window.addEventListener('pagehide',()=>{resetPair();release(true)})
render()
offline(notice,()=>!!(pairing || peer || selected || active || received || $('modal').open))
shared().then(data=>{
  if(data?.files.length) select(data.files)
  else if(data?.text) plain(data.text)
}).catch(()=>notice('Could not load the shared selection. Choose it here instead.',true))
