import {MB,check,encode,decode,id,delay} from './files.js'
const utf8=new TextEncoder(), text=new TextDecoder('utf-8',{fatal:true})
const json=x=>utf8.encode(JSON.stringify(x))
export const validNumber=n=>typeof n==='string' && /^\d{6}$/.test(n)
function privateIP(ip) {
  if(typeof ip!=='string' || !/^(?:0|[1-9]\d{0,2})(?:\.(?:0|[1-9]\d{0,2})){3}$/.test(ip)) return false
  const [a,b,c,d]=ip.split('.').map(Number)
  return Math.max(a,b,c,d)<256 && (a===10 || a===192 && b===168 || a===172 && b>=16 && b<32 ||
    a===169 && b===254 || ip==='127.0.0.1')
}
export function readCode(input) {
  const s=input.trim()
  check(s.length<=6000,'Pairing message too long.')
  const web=s.startsWith('TLW1.')
  let ticket
  try {
    const raw=web?text.decode(fflate.inflateSync(decode(s.slice(5)),{out:new Uint8Array(16384)})):s
    ticket=JSON.parse(raw)
  } catch { throw Error('Use a TossLane browser pairing code.') }
  check(validNumber(ticket?.number) && Number.isSafeInteger(ticket.expires),
    'Choose Pair browser in the installed TossLane app, or Show code in another browser.')
  check(ticket.expires>Date.now() && ticket.expires<=Date.now()+180000,'Pairing code expired. Show a fresh code and check both clocks.')
  if(web) {
    check(['offer','answer'].includes(ticket.type) && /^[0-9a-f]{32}$/.test(ticket.session) &&
      typeof ticket.sdp==='string' && ticket.sdp.length<15000 && ticket.sdp.includes('a=fingerprint:sha-256 ') &&
      ticket.sdp.match(/^m=.*/gm)?.length===1 && /^m=application \d+ UDP\/DTLS\/SCTP webrtc-datachannel/m.test(ticket.sdp))
    check(!ticket.web)
    for(const line of ticket.sdp.split(/\r?\n/).filter(l=>l.startsWith('a=candidate:'))) {
      const candidate=line.split(' ')
      check(candidate[7]==='host' && (privateIP(candidate[4]) || /^[\w-]+\.local$/i.test(candidate[4]) ||
        /^(?:fe[89ab]|f[cd])[0-9a-f:]+$/i.test(candidate[4])),'Pair on a private local network.')
    }
  } else {
    check(ticket.web===1 && Array.isArray(ticket.ips) && ticket.ips.length<=16 && ticket.ips.every(privateIP) &&
      Number.isInteger(ticket.port) && ticket.port<65536 && ticket.port>=(ticket.ips.length?1:0) &&
      /^[0-9a-f]{64}$/.test(ticket.key) && (!ticket.ble || /^[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}$/.test(ticket.ble)))
  }
  return ticket
}
async function lan(ticket) {
  const options={cache:'no-store',redirect:'error',credentials:'omit',referrerPolicy:'no-referrer'}
  const failure='Cannot reach this device. Allow local network access and check both devices are on the same network, or try Bluetooth.'
  let url
  try {
    url=await Promise.any(ticket.ips.map(async ip=>{
      const u='http://'+ip+':'+ticket.port+'/tosslane/v1'
      const r=await fetch(u,{...options,signal:AbortSignal.timeout(12000)})
      check(r.ok && r.headers.get('content-length')==='10' && await r.text()==='TossLane/1')
      return u
    }))
  } catch { throw Error(failure) }
  const stop=new AbortController()
  return {
    close:()=>stop.abort(),
    async exchange(bytes) {
      const r=await fetch(url,{...options,method:'POST',body:bytes,headers:{'Content-Type':'application/octet-stream'},
        signal:AbortSignal.any([AbortSignal.timeout(190000),stop.signal])})
      const n=Number(r.headers.get('content-length'))
      check(r.ok && n>28 && n<=2*MB)
      const b=new Uint8Array(await r.arrayBuffer())
      check(b.length===n)
      return b
    }
  }
}
async function bluetooth(ticket) {
  const device=await navigator.bluetooth.requestDevice({filters:[{services:[ticket.ble]}]})
  const gatt=await device.gatt.connect()
  try {
    const service=await gatt.getPrimaryService(ticket.ble)
    const c=await service.getCharacteristic('52732000-371d-4099-a5d2-31b5a1967da3')
    const header=await c.readValue()
    const size=header.getUint16(1)
    check(header.getUint8(0)===3 && size>=19 && size<=480)
    return {
      close:()=>gatt.disconnect(),
      async exchange(bytes) {
        check(bytes.length<=65535,'The selection is too large for Bluetooth.')
        for(let at=0;at<bytes.length;at+=size) {
          const packet=new Uint8Array(1+Math.min(size,bytes.length-at))
          packet[0]=Number(at+size>=bytes.length)
          packet.set(bytes.subarray(at,at+size),1)
          await c.writeValueWithResponse(packet)
        }
        const end=Date.now()+190000, result=new Uint8Array(65536)
        let offset=0
        while(Date.now()<end) {
          const view=await c.readValue()
          const flag=view.getUint8(0)
          if(flag===2) { await delay(160); continue }
          check(flag<=1 && view.byteLength>1 && offset+view.byteLength-1<=result.length,'Bluetooth link interrupted. Pair again.')
          result.set(new Uint8Array(view.buffer,view.byteOffset+1,view.byteLength-1),offset)
          offset+=view.byteLength-1
          if(flag===1) return result.subarray(0,offset)
        }
        throw Error('Bluetooth pairing timed out.')
      }
    }
  } catch(e) { gatt.disconnect(); throw e }
}
export async function nativeLink(ticket,ble) {
  check(ticket.expires>Date.now(),'Show a new pairing code.')
  const transport=await (ble?bluetooth(ticket):lan(ticket))
  const key=await crypto.subtle.importKey('raw',Uint8Array.from(ticket.key.match(/../g),v=>parseInt(v,16)),'AES-GCM',false,['encrypt','decrypt'])
  const sid=id()
  let seq=0, pending=false
  function params(iv,direction) {
    return {name:'AES-GCM',iv,additionalData:utf8.encode('TossLane/web/1/'+direction)}
  }
  const peer={
    number:ticket.number, native:true, ble, close:transport.close,
    async call(message) {
      check(!pending)
      pending=true
      try {
        const iv=crypto.getRandomValues(new Uint8Array(12))
        const body=json({...message,sid,seq})
        check(body.length+28<=2*MB)
        const sealed=await crypto.subtle.encrypt(params(iv,'request'),key,body)
        const request=new Uint8Array(sealed.byteLength+12)
        request.set(iv); request.set(new Uint8Array(sealed),12)
        const result=await transport.exchange(request)
        const plain=await crypto.subtle.decrypt(params(result.subarray(0,12),'response'),key,result.subarray(12))
        const reply=JSON.parse(text.decode(plain))
        check(reply.sid===sid && reply.seq===seq++)
        check(reply.op!=='error',reply.error)
        return reply
      } finally { pending=false }
    },
    async cancel() {
      if(!pending) await Promise.race([this.call({op:'cancel'}).catch(()=>{}),delay(1500)])
      transport.close()
    }
  }
  return peer
}

// Ordered SCTP frames bound memory both in the browser send buffer and the receiver.
export class BrowserPeer {
  constructor(own,offer,opened,receive,closed) {
    check(window.RTCPeerConnection,'This browser does not support WebRTC. Try Chrome or Firefox.')
    this.session=offer?.session || id()
    this.own=own
    this.pc=new RTCPeerConnection({iceServers:[]})
    const dc=this.dc=this.pc.createDataChannel('TossLane/1',{negotiated:true,id:2,ordered:true})
    dc.binaryType='arraybuffer'
    this.timer=setTimeout(()=>this.fail('Pairing expired. Show a new code.'),120000)
    dc.onopen=()=>{
      clearTimeout(this.timer)
      if(!this.stopped) opened(this)
    }
    dc.onclose=()=>this.fail('The other browser disconnected.')
    dc.onerror=()=>this.fail('Browser connection interrupted.')
    this.pc.onconnectionstatechange=()=>{
      if(this.pc.connectionState==='failed') this.fail('Connection failed. Try the same Wi-Fi or a personal hotspot.')
    }
    this.receive=receive
    this.closed=closed
    this.index=0
    this.parts=[]
    this.length=0
    dc.onmessage=e=>this.frame(e.data).catch(()=>this.fail('Transfer interrupted. Pair again.'))
  }
  async code(ticket) {
    if(ticket) {
      check(ticket.session===this.session)
      this.number=ticket.number
      await this.pc.setRemoteDescription({type:ticket.type,sdp:ticket.sdp})
      if(ticket.type==='answer') return
    }
    await this.pc.setLocalDescription()
    const end=Date.now()+5000
    while(this.pc.iceGatheringState!=='complete' && Date.now()<end) await delay(50)
    const {sdp,type}=this.pc.localDescription
    const local=sdp.split('\r\n').filter(line=>{
      if(!line.startsWith('a=candidate:')) return true
      const p=line.split(' ')
      return p[7]==='host' && (privateIP(p[4]) || /^[\w-]+\.local$/i.test(p[4]) || /^(?:fe[89ab]|f[cd])[a-f0-9:]+$/i.test(p[4]))
    }).join('\r\n')
    check(local.includes('a=candidate:'),'No local connection available. Connect to Wi-Fi or a hotspot and try again.')
    const raw=json({sdp:local,type,number:this.own,session:this.session,expires:Date.now()+120000})
    return 'TLW1.'+encode(fflate.deflateSync(raw))
  }
  async send(message) {
    const packet=json(message)
    check(packet.length<=2*MB)
    const end=Date.now()+60000
    for(let at=0;at<packet.length;at+=16384) {
      while(this.dc.bufferedAmount>256*1024) {
        check(!this.stopped && Date.now()<end)
        await delay(8)
      }
      this.dc.send(packet.subarray(at,at+16384))
    }
    this.dc.send('.')
  }
  async frame(data) {
    if(data!=='.') {
      check(data instanceof ArrayBuffer && data.byteLength>0 && (this.length+=data.byteLength)<=2*MB && this.parts.length<256)
      this.parts.push(new Uint8Array(data))
      return
    }
    const buf=new Uint8Array(this.length)
    let offset=0
    for(const part of this.parts) { buf.set(part,offset); offset+=part.length }
    this.parts=[]; this.length=0
    const {q,r,message}=JSON.parse(text.decode(buf))
    if(r!==undefined) {
      check(this.pending && r===this.pending.q)
      const job=this.pending
      this.pending=null
      clearTimeout(job.timer)
      if(message.op==='error') job.reject(Error(message.error))
      else job.resolve(message)
    } else {
      check(Number.isSafeInteger(q) && !this.responding)
      this.responding=true
      let result
      try { result=await this.receive(message) }
      catch(e) { result={op:'error',error:e.message} }
      await this.send({r:q,message:result})
      this.responding=false
    }
  }
  call(message) {
    check(!this.pending && !this.stopped)
    const q=++this.index
    return new Promise((resolve,reject)=>{
      this.pending={q,resolve,reject,timer:setTimeout(()=>this.fail('No reply. Pair again.'),190000)}
      this.send({q,message}).catch(()=>this.fail('Could not send. Pair again.'))
    })
  }
  fail(reason) {
    if(this.stopped) return
    this.close()
    this.closed(this,reason)
  }
  close() {
    this.stopped=true
    clearTimeout(this.timer)
    if(this.pending) {
      clearTimeout(this.pending.timer)
      this.pending.reject(Error('Disconnected.'))
      this.pending=null
    }
    this.dc.close(); this.pc.close()
  }
  cancel() { this.close() }
}
