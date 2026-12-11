import {check} from './files.js'
import {readCode} from './links.js'
export const $=id=>document.getElementById(id)
const icons={
  install:'M4 13v6h16v-6M12 3v12m-5-5 5 5 5-5',
  refresh:'M20 10a8.3 8.3 0 1 0-.6 6M20 4v6h-6',
  help:'M22 12a10 10 0 1 1-20 0 10 10 0 0 1 20 0M9 9a3 3 0 1 1 4 2.8c-1 .5-1 1-1 2.2M12 17h.01',
  x:'M6 6l12 12M18 6 6 18',
  dir:'M2.5 19V5a1 1 0 0 1 1-1h6l2 3h9a1 1 0 0 1 1 1v11a1 1 0 0 1-1 1h-17a1 1 0 0 1-1-1Z',
  clip:'M8 5H6a2 2 0 0 0-2 2v13a1 1 0 0 0 1 1h14a1 1 0 0 0 1-1V7a2 2 0 0 0-2-2h-2M8 3h8v5H8zM8 12h8M8 16h5',
  text:'M4 7V4h16v3M12 4v16M8 20h8',
  scan:'M3 9V4a1 1 0 0 1 1-1h5M15 3h5a1 1 0 0 1 1 1v5M3 15v5a1 1 0 0 0 1 1h5M15 21h5a1 1 0 0 0 1-1v-5M3 12h18',
  qr:'M3 3h7v7H3zM14 3h7v7h-7zM3 14h7v7H3zM14 14h3v3h4v4m-7-4v4h3m4-7h.01',
  key:'M14 12a5.5 5.5 0 1 0-2-2l-9 9v2h4l1-3h3v-3zM17 7h.01',
  send:'M3 9 21 3l-6 18-4-8-8-4ZM11 13 21 3',
  save:'M4 14v6h16v-6M12 3v12m-5-5 5 5 5-5',
  shield:'M12 2 3.5 5v6q0 7 8.5 11 8.5-4 8.5-11V5ZM8.5 11.5l2.4 2.4 5-5'
}
for(const e of document.querySelectorAll('[data-icon]')) {
  const name=e.dataset.icon
  const svg=name==='folder'?'<svg class="glyph" viewBox="0 0 96 80" aria-hidden="true"><path fill="#68c4a4" d="M9 62V17q0-5 5-5h24l9 10h34q5 0 5 5v35z"/><g transform="rotate(8 50 36)"><rect x="30" y="6" width="43" height="51" rx="4" fill="#fff"/><path d="M39 16h23M39 23h14" stroke="#9fcdbd" stroke-width="3"/></g><path fill="#a0e6c9" d="M5 34q-1-5 5-5h77q5 0 4 5l-6 34q-1 4-6 4H17q-5 0-6-4Z"/><path d="M48 61V40M39 49l9-9 9 9" stroke-width="4"/></svg>':
    '<svg class="glyph" viewBox="0 0 24 24" aria-hidden="true"><path d="'+icons[name]+'"/></svg>'
  e.insertAdjacentHTML('afterbegin',svg)
}
export function notice(message,bad=false) {
  $('notice').hidden=false
  $('notice').className=bad?'bad':''
  $('notice').firstElementChild.textContent=message
}
$('dismiss').onclick=()=>$('notice').hidden=true
export function element(tag,label='',cls='') {
  const e=document.createElement(tag)
  e.textContent=label
  e.className=cls
  return e
}
export function button(label,action,cls='outline') {
  const b=element('button',label,cls)
  b.onclick=action
  return b
}
function row(...buttons) {
  const div=element('div','','buttons')
  div.append(...buttons)
  return div
}
let cleanup,closeAction
export function close(cancel=false) {
  const cb=closeAction
  reset()
  $('modal').close()
  if(cancel) cb?.()
}
function reset() {
  cleanup?.()
  cleanup=null
  closeAction=null
  $('content').replaceChildren()
}
$('close').onclick=()=>close(true)
$('modal').oncancel=e=>{e.preventDefault();close(true)}
export function dialog(title,cancel) {
  reset()
  closeAction=cancel
  $('heading').textContent=title
  if(!$('modal').open) $('modal').showModal()
  return $('content')
}
export function confirmOffer(number,m,size) {
  return new Promise(resolve=>{
    const body=dialog('From '+number,()=>resolve(false))
    const files=['FILES','REFERENCES'].includes(m.kind)
    const names=element('div',m.items.map(e=>e.path+(e.directory?'/':'')).join('\n'),'items')
    const accept=ok=>{close();resolve(ok)}
    body.append(element('p',m.items.length+' item'+(m.items.length===1?'':'s')+' · '+size+
      (files?' · Save to Downloads after verification.':' · Clipboard item. Choose Copy or Save after verification.')),names,
      row(button('Decline',()=>accept(false)),button('Accept',()=>accept(true),'primary')))
  })
}
export function textEditor(select) {
  const body=dialog('Send text or a link')
  const input=element('textarea')
  input.rows=5
  input.placeholder='Type or paste here'
  body.append(input,button('Use text',()=>{
    if(input.value) { close(); select(input.value) }
  },'primary wide'))
  input.focus()
}
export function help() {
  dialog('How to connect').append(
    element('p','Browsers cannot advertise in the app’s Nearby list. To send from the installed app, select your files there first. To receive in the app, leave its home screen open.'),
    element('p','Tap Pair browser in the installed app, then Scan code here. Allow access to your local network. Supported browsers can also exchange up to 32 KB with Android over Bluetooth.'),
    element('p','For two browsers, join the same local network. Choose Show code on one device. Scan it on the second, then scan the reply on the first. You can also exchange pairing messages privately.'),
    element('p','Keep both screens open. Codes expire in two minutes. Your six digits identify your screen, but anyone with the private code could connect.'),
    element('p','Send up to 256 MB at a time. Save received items before you leave. For offline use, wait for Available offline, then install from your browser menu or add to your home screen.'))
}
function drawQR(message) {
  const qr=qrcode(0,'M')
  qr.addData(message)
  qr.make()
  const n=qr.getModuleCount(), c=element('canvas')
  c.width=c.height=(n+8)*6
  c.setAttribute('aria-label','Private one-time pairing code')
  const ctx=c.getContext('2d')
  ctx.fillStyle='white'
  ctx.fillRect(0,0,c.width,c.height)
  ctx.fillStyle='#061e18'
  for(let y=0;y<n;y++) for(let x=0;x<n;x++) if(qr.isDark(y,x)) ctx.fillRect((x+4)*6,(y+4)*6,6,6)
  return c
}
export function showCode(message,reply,cancel,scan) {
  const body=dialog(reply?'Show this reply':'Pair two browsers',cancel)
  const more=element('details'), raw=element('textarea')
  raw.readOnly=true
  raw.value=message
  raw.setAttribute('aria-label','Pairing message')
  more.append(element('summary','Use a private pairing message'),raw,button('Copy message',async e=>{
    try { await navigator.clipboard.writeText(message);e.target.textContent='Copied' }
    catch {raw.select();e.target.textContent='Select and copy the message'}
  }))
  body.append(element('p',reply?'On the first device, choose Scan reply and scan this code.':'On the second device, open TossLane in the browser and scan this code.'),drawQR(message))
  if(!reply) body.append(row(button('Scan reply',()=>scan(true),'primary'),button('Enter reply',()=>scan(false))))
  body.append(more,element('p','Keep this code private. Expires in two minutes.','note'))
}
export function chooseLink(ticket,connect,cancel) {
  const body=dialog('Connect to '+ticket.number,cancel)
  const choices=row()
  if(ticket.ips.length) choices.append(button('Local network',()=>connect(false),'primary'))
  if(ticket.ble && navigator.bluetooth) choices.append(button('Bluetooth',()=>connect(true)))
  body.append(element('p',choices.children.length?'Allow access when your browser asks. Bluetooth supports small items up to 32 KB.':'This device needs Web Bluetooth. Try Chrome on Android or join the same local network.'), choices)
}
export function scanCode(camera,reply,handle,cancel) {
  const body=dialog(reply?'Scan reply':camera?'Scan a code':'Enter pairing message',cancel)
  const note=element('p',reply?'Use the reply from the second browser.':'Use Pair browser in the installed app, or Show code in another browser.')
  const video=element('video'), canvas=element('canvas'), ctx=canvas.getContext('2d',{willReadFrequently:true})
  video.autoplay=true;video.playsInline=true;video.muted=true;video.hidden=true
  const raw=element('textarea')
  raw.placeholder=reply?'Paste the reply':'Paste a private pairing message'
  const pick=element('input')
  pick.type='file';pick.accept='image/*';pick.hidden=true;pick.id='qrImage'
  let stopped=false,stream
  function stopCamera() {
    stream?.getTracks().forEach(t=>t.stop())
    video.srcObject=null
    video.hidden=true
  }
  cleanup=()=>{stopped=true;stopCamera()}
  function submit(s) {
    if(stopped) return
    try {
      const t=readCode(s)
      check(reply?t.type==='answer':t.type!=='answer','Use the code from the correct screen.')
      cleanup()
      handle(t)
    } catch(e) { note.textContent=e.message }
  }
  const read=(src,w,h)=>{
    const scale=Math.min(1,1280/Math.max(w,h))
    canvas.width=w*scale;canvas.height=h*scale
    ctx.drawImage(src,0,0,canvas.width,canvas.height)
    return jsQR(ctx.getImageData(0,0,canvas.width,canvas.height).data,canvas.width,canvas.height,{inversionAttempts:'dontInvert'})?.data
  }
  pick.onchange=async()=>{
    if(!pick.files[0]) return
    try {
      const image=await createImageBitmap(pick.files[0])
      const s=read(image,image.width,image.height)
      image.close()
      if(s) submit(s)
      else note.textContent='No readable code. Try a clearer image.'
    } catch { note.textContent='Choose a clear image of the QR code.' }
    pick.value=''
  }
  async function start() {
    try {
      stream=await navigator.mediaDevices.getUserMedia({video:{facingMode:'environment',width:{ideal:1280}}})
      if(stopped) return stopCamera()
      video.srcObject=stream;video.hidden=false
      await video.play()
      const tick=()=>{
        if(stopped || !video.srcObject) return
        if(video.videoWidth) {
          const s=read(video,video.videoWidth,video.videoHeight)
          if(s) submit(s)
        }
        if(!stopped) setTimeout(tick,220)
      }
      tick()
    } catch { stopCamera(); note.textContent='Camera unavailable. Choose a QR image or paste a pairing message.' }
  }
  body.append(note,video,pick,row(button('Choose QR image',()=>pick.click()),button('Camera',()=>{if(!stream) start()})),raw,
    button('Connect',()=>submit(raw.value),'primary wide'))
  if(camera) start()
  else raw.focus()
}
