package lane

import java.io.*
import java.net.*
import java.util.Base64
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicBoolean
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.*
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString

@Serializable
data class BrowserCode(val number: String, val ips: List<String>, val port: Int,
                       val key: String, val expires: Long, val ble: String = "", val web: Int = 1)

@Serializable
internal data class WebMessage(val op: String, val sid: String = "", val seq: Int = 0,
    val alias: String = "", val manifest: Manifest? = null, val index: Int = -1,
    val data: String = "", val error: String = "")

private const val WEB_LIMIT = 2 * CHUNK
private const val TTL = 120000L
private const val ENDPOINT = "/tosslane/v1"

// One authenticated, lock-step exchange. Both the LAN and GATT transports
// carry the same sealed messages. Only an explicit browser pairing opens them.
class BrowserLink(private val scope: CoroutineScope, val number: String, lan: Boolean, localTest: Boolean) : Closeable {
    private val key = ByteArray(32).also(random::nextBytes)
    private val secret = SecretKeySpec(key, "AES")
    private val server = if (lan) ServerSocket(0, 4, if (localTest) InetAddress.getByName("127.0.0.1") else null) else null
    private val started = now()
    private val hosts = if (!lan) emptyList() else if (localTest) listOf("127.0.0.1") else
        addresses().filterIsInstance<Inet4Address>().filter { it.isSiteLocalAddress || it.isLinkLocalAddress }.map { it.hostAddress!! }
    fun code(ble: String) = BrowserCode(number, hosts, server?.localPort ?: 0, key.hex(), started + TTL, ble)
    private val slots = Semaphore(4)
    private val closed = AtomicBoolean()
    private data class Call(val message: WebMessage, val reply: CompletableFuture<WebMessage> = CompletableFuture())
    private val queue = ArrayBlockingQueue<Call>(1)
    @Volatile private var current: Call? = null
    @Volatile var bluetooth = false
        private set
    private var session = ""
    private var sequence = 0
    private var lastHash = ""
    private var lastReply = byteArrayOf()
    private fun crypt(input: ByteArray, decrypt: Boolean): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        val iv = if (decrypt) input.copyOfRange(0,12) else ByteArray(12).also(random::nextBytes)
        cipher.init(if (decrypt) Cipher.DECRYPT_MODE else Cipher.ENCRYPT_MODE,secret,GCMParameterSpec(128,iv))
        cipher.updateAAD(("TossLane/web/1/" + if (decrypt) "request" else "response").toByteArray())
        return if (decrypt) cipher.doFinal(input,12,input.size-12) else iv + cipher.doFinal(input)
    }
    @Synchronized fun exchange(bytes: ByteArray, viaBle: Boolean): ByteArray {
        require(!closed.get() && bytes.size in 29..WEB_LIMIT)
        val hash = bytes.hash()
        if (lastHash == hash) return lastReply
        val plain = crypt(bytes,true).also(::checkStructure)
        val msg = codec.decodeFromString<WebMessage>(plain.decodeToString(throwOnInvalidSequence=true))
        require(msg.seq == sequence && idPattern.matches(msg.sid))
        if (sequence == 0) {
            require(msg.op == "hello" && now() <= started + TTL && deviceNumber.matches(msg.alias))
            session = msg.sid
            bluetooth = viaBle
        }
        require(session == msg.sid && bluetooth == viaBle)
        val call = Call(msg)
        check(queue.offer(call))
        val result = call.reply.get(185,TimeUnit.SECONDS).copy(sid=session,seq=sequence++)
        val encoded = codec.encodeToString(result).toByteArray()
        require(encoded.size < WEB_LIMIT - 28)
        lastReply = crypt(encoded,false)
        lastHash = hash
        return lastReply
    }
    internal fun next(check: () -> Unit): WebMessage {
        val deadline = if (session.isEmpty()) started + TTL else now() + 180000
        while (!closed.get() && now() < deadline) {
            check()
            val call = queue.poll(250,TimeUnit.MILLISECONDS) ?: continue
            current = call
            if (call.message.op == "cancel") { reply(WebMessage("cancel")); throw Stopped(true) }
            return call.message
        }
        throw Declined("Browser pairing expired. Show a new code.")
    }
    internal fun reply(result: WebMessage) { current?.reply?.complete(result); current = null }

    init {
        if (server != null) scope.launch(Dispatchers.IO) {
            while (isActive && !closed.get()) {
                val socket = try { server.accept() } catch (_: IOException) { break }
                if (!slots.tryAcquire()) { socket.close(); continue }
                launch {
                    try { socket.use { http(it) } } catch (_: Exception) { /* Reject malformed clients without logging data. */ }
                    finally { slots.release() }
                }
            }
        }
    }
    private fun http(s: Socket) {
        require(s.inetAddress.isLoopbackAddress || onLink(s.inetAddress,s.localAddress))
        s.soTimeout = 6000
        val input = BufferedInputStream(s.getInputStream())
        val header = StringBuilder()
        while (!header.endsWith("\r\n\r\n")) {
            val b = input.read()
            require(b in 9..126 && header.length < 8192)
            header.append(b.toChar())
        }
        val lines = header.toString().split("\r\n")
        val method = lines.first().substringBefore(' ')
        require(lines.first() == "$method $ENDPOINT HTTP/1.1" && method in listOf("POST","OPTIONS","GET"))
        val fields = lines.drop(1).filter { it.isNotBlank() }.associate { it.substringBefore(':').lowercase() to it.substringAfter(':').trim() }
        val origin = fields["origin"].orEmpty()
        require(origin == "https://strajnarfilip.github.io" || origin.matches(Regex("http://(localhost|127\\.0\\.0\\.1):[0-9]{1,5}")))
        require("transfer-encoding" !in fields)
        val body = when(method) {
            "OPTIONS" -> byteArrayOf()
            "GET" -> "TossLane/1".toByteArray()
            else -> {
                val size = fields["content-length"]?.toInt() ?: error("Missing length")
                require(size in 29..WEB_LIMIT)
                exchange(ByteArray(size).also(DataInputStream(input)::readFully),false)
            }
        }
        val response = listOf("HTTP/1.1 200 OK","Connection: close","Content-Type: application/octet-stream",
            "Cache-Control: no-store","Access-Control-Allow-Origin: $origin","Access-Control-Allow-Private-Network: true",
            "Access-Control-Allow-Headers: Content-Type","Access-Control-Allow-Methods: OPTIONS, GET, POST",
            "Content-Length: "+body.size,"","").joinToString("\r\n")
        s.getOutputStream().apply { write(response.toByteArray()); write(body); flush() }
    }
    override fun close() {
        if (!closed.compareAndSet(false,true)) return
        server?.close()
        val error = WebMessage("error",error="The other device closed the connection.")
        reply(error)
        queue.poll()?.reply?.complete(error)
    }
}

// Web jobs are one-shot visitors. They cannot set a trusted credential or
// claim a pending native job. All output goes through the native verifier.
internal fun Engine.webTransfer(link: BrowserLink, payload: Payload?, checkStop: () -> Unit,
                                approval: (Offer) -> Approval) {
    val other = link.next(checkStop).alias
    browserCode.value = null
    status.value = Status(Phase.WAITING,"Connected to $other • Waiting for selection")
    val route = if (link.bluetooth) Link.BLE else Link.IP
    val limit = if (link.bluetooth) 32768L else 16L * 1024 * CHUNK
    fun next() = link.next(checkStop)
    fun ok() = link.reply(WebMessage("ok"))
    fun statusFor(done: Long, total: Long, start: Long) {
        val action = if (payload == null) "Receiving from " else "Sending to "
        status.value = Status(Phase.TRANSFERRING,action+other,done,total,done*1000/(now()-start).coerceAtLeast(1),link=route)
    }
    if (payload != null) {
        val (m,paths) = prepare(payload.files,payload.kind) { done,total ->
            checkStop()
            status.value = Status(Phase.PREPARING,"Checking files",done,total)
        }
        if (m.bytes > limit || codec.encodeToString(m).toByteArray().size > 1024*1024)
            throw Declined("Selection too large for this browser connection. Try a local network or a smaller selection.")
        val job = JobData(m,token(),other,"",sources=paths)
        status.value = Status(Phase.WAITING,"Waiting for $other")
        link.reply(WebMessage("offer",alias=link.number,manifest=m))
        val cursor = Cursor(m,emptySet())
        val start = now()
        for ((index,chunk) in cursor.layout.withIndex()) {
            val q = next()
            require(q.op == "read" && q.index == index)
            val bytes = readChunk(File(paths[chunk.file]),m.items[chunk.file],chunk.index)
            link.reply(WebMessage("chunk", index=index, data=Base64.getEncoder().encodeToString(bytes)))
            cursor.ack(index, bytes.size)
            statusFor(cursor.done,m.bytes,start)
        }
        require(next().op == "verified")
        store.finish(job,job.sourceRoots())
        if (job.clip) job.sourceRoots().map(::File).filter { it.parentFile?.parentFile == File(store.home,"outbox") }.forEach(::eraseTree)
        onSendComplete(job)
        status.value = Status(Phase.COMPLETE,"Verified by $other",m.bytes,m.bytes)
        ok()
        return
    }
    link.reply(WebMessage("ready",alias=link.number))
    val request = next()
    require(request.op == "offer")
    val m = checkNotNull(request.manifest).validate(::normalize).copy(id=token(16))
    if (m.bytes > limit) throw Declined("Selection too large. Try a local network or a smaller selection.")
    if (!settings.value.canOffer(null,now())) throw Declined("Enable nearby offers to receive from a browser.")
    if (m.kind != Content.FILES && incoming.value != null) throw Declined("Review the previous clipboard first.")
    status.value = Status(Phase.WAITING,"Offer from $other")
    val answer = approval(Offer(other,m,false,false,false,true,false,folder,browser=true))
    if (!answer.accept) throw Declined("Offer declined")
    val dest = if (m.kind != Content.FILES) File(store.home,"inbox/"+m.id) else File(answer.destination.ifBlank { folder })
    val job = JobData(m,token(),other,"",destination=dest.path)
    val sink = Sink(store,job)
    try {
        onAccepted(job)
        val cursor = sink.reconcile(checkStop)
        val start = now()
        ok()
        for ((index,chunk) in cursor.layout.withIndex()) {
            val q = next()
            require(q.op == "chunk" && q.index == index)
            val data = Base64.getDecoder().decode(q.data)
            sink.put(m.items[chunk.file],chunk.index,data)
            cursor.ack(index,data.size)
            statusFor(cursor.done,m.bytes,start)
            ok()
        }
        require(next().op == "finish")
        status.value = Status(Phase.VERIFYING,"Verifying files",m.bytes,m.bytes)
        val files = sink.commit(checkStop)
        val where = if (job.clip) {
            if (m.kind == Content.HTML) File(files.single()).let { durable(it,cleanHtml(it.readText()).toByteArray()) }
            incoming.value = Payload(files.map(::File),m.kind)
            "Ready to copy or save"
        } else "Saved to " + onCommit(sink.job,files)
        store.finish(sink.job,files)
        if (!job.clip) runCatching { onPublished(files) }
        status.value = Status(Phase.COMPLETE,where,m.bytes,m.bytes)
        link.reply(WebMessage("verified"))
    } finally {
        if (sink.stage.exists()) eraseTree(sink.stage)
        store.remove(job)
    }
}
