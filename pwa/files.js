export const MB = 1048576, MAX = 256 * MB
const encoder = new TextEncoder()
export const id = () => Array.from(crypto.getRandomValues(new Uint8Array(16)),n=>n.toString(16).padStart(2,'0')).join('')
export const delay = ms => new Promise(resolve=>setTimeout(resolve,ms))
export function check(ok, message='Invalid transfer. Pair again with the other device.') {
  if (!ok) throw new Error(message)
}
export function bytes(n) {
  const power = Math.max(0,Math.min(3,Math.floor(Math.log(n || 1)/Math.log(1024))))
  return (n/1024**power).toFixed(power && n<10*1024**power ? 1 : 0)+' '+['B','KB','MB','GB'][power]
}
export function encode(bin) {
  let s = ''
  for(let at=0; at<bin.length; at+=16384) s += String.fromCharCode(...bin.subarray(at,at+16384))
  return btoa(s)
}
export const decode = s => Uint8Array.from(atob(s),c=>c.charCodeAt(0))
const fold = s=>s.normalize('NFC').toUpperCase().toLowerCase()
function pathParts(path) {
  check(typeof path==='string' && path.length<=2048)
  const parts = path.split('/')
  check(parts.length<=64)
  for (const p of parts) {
    check(p.trim() && !/[. ]$|[\x00-\x1f\x7f-\x9f\\:*?"<>|\u2028-\u202e\u2066-\u2069]/.test(p) &&
      !/^(con|prn|aux|nul|com[1-9¹²³]|lpt[1-9¹²³])$/i.test(p.split('.')[0].trimEnd()) &&
      encoder.encode(p).length<=240 && p===new TextDecoder().decode(encoder.encode(p)),
      'Unsafe file name. Rename the file and try again.')
  }
  return parts
}
export function validate(m,limit=MAX) {
  check(m?.version===1 && m.chunkSize===MB && /^[a-f0-9]{32}$/.test(m.id) &&
    ['FILES','REFERENCES','TEXT','HTML','IMAGE'].includes(m.kind) &&
    Array.isArray(m.items) && m.items.length>0 && m.items.length<=4096)
  const names = new Set(), dirs = new Set()
  const digest = s=>typeof s==='string' && /^[a-f0-9]{64}$/.test(s)
  let total = 0
  for(const e of m.items) {
    const path = pathParts(e.path)
    check(path.length===1 || dirs.has(path.slice(0,-1).join('/')))
    check(!names.has(fold(e.path)), 'Two paths would overwrite each other.')
    names.add(fold(e.path))
    check(typeof e.directory==='boolean' && Number.isSafeInteger(e.size) && e.size>=0 &&
      Array.isArray(e.chunks) && e.chunks.length===Math.ceil(e.size/MB))
    if(e.directory) {
      check(!e.size && e.sha256==='')
      dirs.add(e.path)
    } else check(digest(e.sha256) && e.chunks.every(digest))
    total+=e.size
    check(total<=limit, 'This connection supports up to '+bytes(limit)+'. Choose a smaller selection.')
  }
  if(!['FILES','REFERENCES'].includes(m.kind))
    check(m.items.length===1 && !m.items[0].directory && total<=(m.kind==='IMAGE'?32:2)*MB, 'Clipboard item too large.')
  check(encoder.encode(JSON.stringify(m)).length<=MB,'Too many items. Send a smaller selection.')
  return total
}
export function selection(files,kind='FILES') {
  const entries = [], seen = new Set()
  let size=0
  for (const f of files) {
    const parts=pathParts(f.webkitRelativePath || f.name)
    for (let i=1;i<parts.length;i++) {
      const path=parts.slice(0,i).join('/')
      if(!seen.has(fold(path))) {
        seen.add(fold(path))
        entries.push({path})
      }
    }
    let path=parts.join('/')
    if(parts.length===1) {
      const dot=path.lastIndexOf('.'), base=dot>0?path.slice(0,dot):path, ext=dot>0?path.slice(dot):''
      for(let n=2;seen.has(fold(path));n++) path=base+' ('+n+')'+ext
    }
    check(!seen.has(fold(path)),'Two file names conflict. Rename one and try again.')
    seen.add(fold(path))
    entries.push({path,file:f})
    size+=f.size
    check(size<=MAX && entries.length<=4096,'Choose up to 256 MB and 4,096 items. Use the installed app for larger transfers.')
  }
  check(entries.length,'Choose a folder containing files.')
  return {entries,kind,size}
}
async function block(file, i) {
  return new Uint8Array(await file.slice(i*MB,(i+1)*MB).arrayBuffer())
}
export async function prepare(s, report, limit) {
  let done=0
  const m={id:id(),version:1,chunkSize:MB,kind:s.kind,items:[]}
  for(const {path,file} of s.entries) {
    const item={path,directory:!file,size:file?.size||0,sha256:'',chunks:[]}
    if(file) {
      const hash=sha256.create()
      for(let i=0;i*MB<file.size;i++) {
        const b=await block(file,i)
        hash.update(b)
        item.chunks.push(sha256(b))
        await report(done+=b.length)
      }
      item.sha256=hash.hex()
    }
    m.items.push(item)
  }
  validate(m,limit)
  return m
}
export async function* outgoing(s,m) {
  let index=0
  for(const [k,e] of m.items.entries()) {
    for(const [i,digest] of e.chunks.entries()) {
      const b=await block(s.entries[k].file,i)
      check(sha256(b)===digest,'The file changed. Select it again.')
      yield {op:'chunk',index:index++,data:encode(b),length:b.length}
    }
  }
}
export class Receiver {
  constructor(m,limit) {
    this.total=validate(m,limit)
    this.manifest=m
    this.parts=m.items.map(()=>[])
    this.layout=m.items.flatMap((e,k)=>e.chunks.map((digest,i)=>({digest,k,length:Math.min(MB,e.size-i*MB)})))
    this.index=0
    this.done=0
  }
  add(msg) {
    check(msg.op==='chunk' && msg.index===this.index && typeof msg.data==='string' && msg.data.length<=1400000)
    const {k,digest,length}=this.layout[this.index]
    const b=decode(msg.data)
    check(b.length===length && sha256(b)===digest,'A chunk failed verification. Send the file again.')
    this.parts[k].push(new Blob([b]))
    this.done+=b.length
    this.index++
  }
  async finish() {
    check(this.index===this.layout.length,'The transfer ended early.')
    const files=[]
    for(const [k,e] of this.manifest.items.entries()) {
      if(e.directory) continue
      const hash=sha256.create()
      for(const part of this.parts[k]) hash.update(new Uint8Array(await part.arrayBuffer()))
      check(e.sha256===hash.hex(),'File verification failed. Send the file again.')
      files.push({path:e.path,blob:new Blob(this.parts[k])})
    }
    return {files, manifest:this.manifest, total:this.total}
  }
}
export function sanitized(html) {
  return DOMPurify.sanitize(html,{ALLOWED_TAGS:['b','strong','i','em','p','br','ol','ul','li','pre','code','u','s','blockquote'],ALLOWED_ATTR:[]})
}
export function textOnly(html) {
  const doc=new DOMParser().parseFromString(sanitized(html).replace(/<br\s*\/?>|<\/(?:li|p)>/gi,'\n'),'text/html')
  return doc.body.textContent
}
export async function download(item) {
  const {manifest,files}=item
  if(manifest.items.length===1 && files.length) {
    const {path,blob}=files[0]
    if(manifest.kind==='HTML') return [path,new Blob([sanitized(await blob.text())],{type:'text/html'})]
    return [path,blob]
  }
  const zip=Object.create(null)
  for(const e of manifest.items) if(e.directory) zip[e.path+'/']=new Uint8Array()
  for(const f of files) zip[f.path]=new Uint8Array(await f.blob.arrayBuffer())
  return ['TossLane.zip',new Blob([fflate.zipSync(zip,{level:0})],{type:'application/zip'})]
}
