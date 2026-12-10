package lane

import java.io.*
import java.net.*
import java.util.BitSet
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.serialization.encodeToString

data class Approval(val accept: Boolean, val remember: Boolean = false, val destination: String = "",
                    val password: String = "", val plain: Boolean = false)
data class Offer(val alias: String, val manifest: Manifest, val trusted: Boolean,
                 val password: Boolean, val plain: Boolean, val authenticated: Boolean,
                 val remember: Boolean, val destination: String,
                 val reply: CompletableDeferred<Approval> = CompletableDeferred())
data class Payload(val files: List<File>, val kind: Content = Content.FILES, val preview: String = "")
class Stopped(val cancel: Boolean) : IOException()
class WrongPeer : IOException()
class BadPassword : IOException()
private const val PAUSE = -1
private const val CANCEL = -2
private const val FINISH = -3

class Engine(val store: Store, val defaultFolder: File, port: Int = 0, discover: Boolean = true,
             bind: InetAddress? = null) : Closeable {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val server = ServerSocket(port, 8, bind)
    val discovery = Discovery(scope, server.localPort, discover)
    val settings = MutableStateFlow(store.settings())
    val status = MutableStateFlow(Status())
    val offer = MutableStateFlow<Offer?>(null)
    val incoming = MutableStateFlow<Payload?>(null)
    val pending = MutableStateFlow(store.jobs())
    val history = MutableStateFlow(store.history())
    val alias get() = aliasOf(discovery.id.value)
    val folder get() = settings.value.destination.ifEmpty { defaultFolder.path }
    var dial: (Candidate) -> Pipe = ::dialTcp
    var onAccepted: (JobData) -> Unit = {}
    var onCommit: (JobData, List<String>) -> String = { _, files -> files.first() }
    var onSendComplete: (JobData) -> Unit = {}
    private val busy = AtomicBoolean()
    @Volatile private var stop = 0
    @Volatile var open = true
    @Volatile private var active: Pipe? = null
    private var started = 0L
    private var initial = 0L
    private val speeds = mutableMapOf<Candidate, Long>()
    init {
        discovery.run()
        scope.launch {
            while (isActive) {
                discovery.visible = open && settings.value.visible(now()) != Visibility.HIDDEN
                discovery.lan = open && Link.IP in settings.value.enabled
                delay(500)
            }
        }
        scope.launch {
            while (isActive) {
                val sock = try { server.accept() } catch (_: SocketException) { break }
                accept(Tcp(sock))
            }
        }
    }
    @Synchronized fun configure(update: (Settings) -> Settings) {
        val s = update(settings.value)
        store.save(s)
        settings.value = s
    }
    private fun remember(name: String, key: String) {
        if (key.isEmpty()) return
        require(digestPattern.matches(key))
        configure { it.copy(pairs = (listOf(Trust(name, key)) + it.pairs.filter { p -> p.secret != key }).take(64)) }
    }
    fun clearHistory() { store.clear(); history.value = emptyList() }
    private fun refresh() { pending.value = store.jobs(); history.value = store.history() }
    private fun checkStop() { if (stop != 0) throw Stopped(stop == CANCEL) }
    private fun progress(j: JobData, cursor: Cursor, link: Link) {
        val elapsed = (now() - started).coerceAtLeast(1)
        val rate = (cursor.done - initial) * 1000 / elapsed
        status.value = Status(Phase.TRANSFERRING, if (j.sending) "Sending to " + j.alias else "Receiving from " + j.alias,
            cursor.done, j.manifest.bytes, rate, j.id, link)
    }
    private fun runLocked(pipe: Pipe? = null, block: () -> Unit): Job? {
        if (!busy.compareAndSet(false, true)) { pipe?.close(); return null }
        stop = 0
        return scope.launch {
            try { block() }
            catch (_: CancellationException) { }
            catch (e: Exception) {
                val id = status.value.id
                val saved = id.takeIf { idPattern.matches(it) }?.let(store::job)
                val stopped = e as? Stopped
                if (stopped != null || stop != 0) {
                    val cancel = stopped?.cancel == true || stop == CANCEL
                    if (saved != null) {
                        if (cancel) discard(saved) else store.save(saved.copy(paused = true))
                    }
                    status.value = Status(if (cancel) Phase.CANCELLED else Phase.PAUSED,
                        if (cancel) "Cancelled" else "Paused • Resume when ready", id = id)
                } else if (e !is WrongPeer || saved != null) {
                    val message = when (e) {
                        is Changed, is Space, is Declined -> e.message!!
                        is BadPassword -> "Password did not match. Send again."
                        is AccessDeniedException, is SecurityException -> "Access denied. Select another folder."
                        is IllegalArgumentException -> "Invalid or unsafe transfer. Check the selection."
                        is WrongPeer -> "Device changed. Reconnect to the original device."
                        else -> "Connection interrupted. Bring devices close and resume."
                    }
                    if (saved != null && !saved.authorized && (e is Declined || e is BadPassword)) discard(saved)
                    status.value = Status(Phase.FAILED, message, id = id)
                }
            } finally {
                offer.value = null
                runCatching { pipe?.close() }
                active = null
                refresh()
                busy.set(false)
            }
        }
    }
    fun pause() { stop = PAUSE; offer.value?.reply?.complete(Approval(false)) }
    fun cancel(id: String = status.value.id) {
        if (busy.get() && id == status.value.id) {
            stop = CANCEL
            offer.value?.reply?.complete(Approval(false))
        } else if (idPattern.matches(id)) runLocked {
            val j = store.job(id) ?: return@runLocked
            if (j.sending && j.authorized) runCatching { transmit(j, "", "", true) }
            discard(j)
            status.value = Status(Phase.CANCELLED, "Cancelled")
        }
    }
    private fun discard(j: JobData) {
        if (!j.sending) eraseTree(j.stage())
        if (j.sending && j.clip) j.sourceRoots().map(::File).filter { it.parentFile?.parentFile == File(store.home, "outbox") }.forEach(::eraseTree)
        store.remove(j)
    }
    fun send(payload: Payload, peer: Peer, password: String = "", plain: Boolean = false): Job? = runLocked {
        require(!plain || allowPlain(true, settings.value.allowClear, password.isNotEmpty(), Link.IP))
        status.value = Status(Phase.PREPARING, "Preparing files")
        val (m, files) = prepare(payload.files, payload.kind) { done, total ->
            checkStop()
            status.value = Status(Phase.PREPARING, "Checking files", done, total)
        }
        require(peer.routes.none { it.link == Link.NFC } || m.bytes <= NFC_LIMIT)
        val j = JobData(m, token(), peer.alias, peer.id, files, peer.routes, password = password.isNotEmpty(), plain = plain)
        store.save(j)
        transmit(j, peer.bootstrap, password)
    }
    fun resume(id: String, password: String = ""): Job? = runLocked {
        val j = checkNotNull(store.job(id)).copy(paused = false)
        store.save(j)
        if (!j.sending) {
            status.value = Status(Phase.IDLE, "Ready • Resume on the sending device", id = id)
        } else {
            status.value = Status(Phase.PREPARING, "Rechecking files", total = j.manifest.bytes, id = id)
            verifySources(j) { checkStop(); status.value = status.value.copy(done = it) }
            transmit(j, "", password)
        }
    }
    private fun routes(j: JobData): List<Estimate> {
        val nearby = discovery.peers.value.filter { it.id == j.peer || j.authorized }.flatMap { it.routes }
        return ranked((j.routes + nearby).distinct().map {
            val speed = when (it.link) { Link.RFCOMM -> 100000L; Link.BLE -> 12000L; else -> 20000000L }
            Estimate(it, if (it.link == Link.IP) 100 else 1000, speeds[it] ?: speed)
        }, j.manifest.bytes, settings.value)
    }
    private fun transmit(first: JobData, key: String, password: String, cancel: Boolean = false) {
        var attempt = 0
        var last: Exception = WrongPeer()
        while (true) {
            val j = store.job(first.id) ?: return
            status.value = Status(Phase.CONNECTING, "Connecting to " + j.alias, id = j.id)
            checkStop()
            val candidates = routes(j)
            if (candidates.isEmpty()) throw Declined("No available connection. Check Advanced or scan a new QR code.")
            for (estimate in candidates) {
                val saved = store.job(first.id) ?: return
                try {
                    dial(estimate.route).use { pipe ->
                        active = pipe
                        val c = Channel(pipe, false, if (saved.authorized) "" else key)
                        outgoing(c, saved, password, estimate, cancel)
                    }
                    return
                } catch (e: IOException) {
                    if (e is Stopped || e is Declined || e is Changed || e is BadPassword) throw e
                    last = e
                    checkStop()
                } finally { active = null }
            }
            if (cancel || ++attempt > 5 || (!j.authorized && key.isNotEmpty())) throw last
            status.value = Status(Phase.RETRYING, "Reconnecting • Keeping verified progress", id = j.id)
            repeat((backoff(attempt) / 100).toInt()) { checkStop(); Thread.sleep(100) }
        }
    }
    private fun outgoing(c: Channel, original: JobData, password: String, estimate: Estimate, cancel: Boolean) {
        var j = original
        val hello = c.receive<Hello>()
        require(hello.version == VERSION && hello.maxChunk >= CHUNK && hello.features.contains("sha256"))
        if (!j.authorized && j.peer.isNotEmpty() && hello.id != j.peer) throw WrongPeer()
        require(idPattern.matches(hello.id) && hello.alias == aliasOf(hello.id))
        val pair = settings.value.pairs.find { p -> hello.proofs.any { matches(it, proof(p.secret, "hello/" + c.binding)) } }
        val auth = if (j.authorized) j.secret else pair?.secret
        val tag = auth?.let { proof(it, "send/" + c.binding + j.id + cancel) }.orEmpty()
        c.send(Request(j.id, alias, tag, j.authorized, j.password, j.plain, cancel))
        var d = c.receive<Decision>(2 * CHUNK)
        if (d.action == "complete") {
            val receipt = proof(j.secret, "receipt/" + j.id)
            if (!matches(d.pair, proof(receipt, c.binding))) throw WrongPeer()
            complete(j)
            return
        }
        if (j.authorized) {
            if (!matches(d.pair, proof(j.secret, "receive/" + c.binding))) throw WrongPeer()
            if (cancel) return
            if (d.action == "pause") throw Stopped(false)
            if (d.action == "cancel") throw Stopped(true)
        } else {
            if (d.action != "offer") throw Declined("Unavailable. Check the other device’s visibility.")
            status.value = Status(Phase.WAITING, "Waiting for " + hello.alias, id = j.id)
            if (j.password) {
                if (password.isBlank()) throw BadPassword()
                try { c.password(password, true) } catch (_: Exception) { throw BadPassword() }
            }
            c.send(j.manifest, minOf(MAX_MANIFEST, hello.maxOffer))
            d = c.receive(2 * CHUNK)
            if (d.action != if (j.plain) "accept-clear" else "accept") throw Declined("Offer declined")
            require(!j.plain || allowPlain(true, settings.value.allowClear, j.password, c.pipe.link))
            if (d.pair.isNotEmpty()) remember(hello.alias, d.pair)
            j = j.copy(authorized = true, alias = hello.alias, peer = hello.id, trust = pair?.secret ?: d.pair)
            store.save(j)
            c.send(j.secret)
            d = c.receive(2 * CHUNK)
        }
        if (d.action != "ready") throw Declined("Receiver unavailable. Check free space and resume.")
        val cursor = Cursor(j.manifest, d.verified.toSet())
        val bits = BitSet().apply { cursor.ranges.forEach { set(it) } }
        started = now()
        initial = cursor.done
        progress(j, cursor, c.pipe.link)
        var n = 0
        for ((index, entry) in j.manifest.items.withIndex()) for (i in entry.chunks.indices) {
            val global = n++
            if (global in cursor.ranges) continue
            if (stop != 0) { c.output.writeInt(stop); c.output.flush(); checkStop() }
            val bytes = readChunk(File(j.sources[index]), entry, i)
            c.chunk(global, bytes, j.plain)
            val ack = c.input.readInt()
            if (ack == PAUSE || ack == CANCEL) throw Stopped(ack == CANCEL)
            require(ack == global)
            cursor.ack(global, bytes.size)
            bits.set(global)
            store.ranges(j.id, bits)
            progress(j, cursor, c.pipe.link)
            speeds[estimate.route] = status.value.rate
            if (c.pipe.link in listOf(Link.BLE, Link.RFCOMM)) {
                val next = routes(j).firstOrNull { it.route.link == Link.IP }
                if (next != null && upgrade(estimate.copy(bytesPerSecond = status.value.rate), next,
                        j.manifest.bytes - cursor.done, now() - started)) {
                    dial(next.route).close()
                    throw IOException("Upgrade")
                }
            }
        }
        c.output.writeInt(if (stop == 0) FINISH else stop)
        c.output.flush()
        checkStop()
        status.value = status.value.copy(phase = Phase.VERIFYING, message = "Verifying on " + j.alias)
        val done = c.input.readInt()
        if (done == PAUSE || done == CANCEL) throw Stopped(done == CANCEL)
        require(done == FINISH)
        complete(j)
    }
    private fun complete(j: JobData) {
        store.finish(j, j.sourceRoots())
        onSendComplete(j)
        status.value = Status(Phase.COMPLETE, "Verified by " + j.alias, j.manifest.bytes, j.manifest.bytes, id = j.id)
    }

    fun accept(pipe: Pipe) = runLocked(pipe) {
        active = pipe
        if (!open || pipe.link !in settings.value.enabled) return@runLocked
        val c = Channel(pipe, true, bootstrap = discovery::redeem)
        val s = settings.value
        val id = discovery.id.value
        c.send(Hello(id, aliasOf(id), s.pairs.map { proof(it.secret, "hello/" + c.binding) }))
        val req = c.receive<Request>()
        require(idPattern.matches(req.id) && req.alias.matches(Regex("[A-Za-z ]{3,25}[0-9]{2}")))
        fun valid(key: String) = matches(req.proof, proof(key, "send/" + c.binding + req.id + req.cancel))
        val old = store.job(req.id)
        if (req.resume) {
            val receipt = store.receipts().find { it.id == req.id }
            if (receipt != null) {
                c.send(Decision("complete", proof(receipt.key, c.binding)))
                return@runLocked
            }
            if (old == null || old.sending || !old.authorized || !valid(old.secret)) throw WrongPeer()
            val key = proof(old.secret, "receive/" + c.binding)
            status.value = Status(Phase.CONNECTING, "Restoring transfer", id = old.id)
            if (req.cancel) { discard(old); c.send(Decision("cancel", key)); status.value = Status(Phase.CANCELLED); return@runLocked }
            if (old.paused) { c.send(Decision("pause", key)); throw Stopped(false) }
            receive(c, old, key)
        } else {
            val pair = s.pairs.find { valid(it.secret) }
            if (!s.canOffer(pair, now()) || old != null || req.cancel || pending.value.size >= 32 ||
                (req.plain && !allowPlain(true, s.allowClear, req.password, pipe.link))) {
                c.send(Decision("deny")); return@runLocked
            }
            c.send(Decision("offer"))
            val sender = pair?.alias ?: req.alias
            status.value = Status(Phase.WAITING, "Offer from $sender", id = req.id)
            var answer: Approval? = null
            if (req.password) {
                val prompt = Offer(sender, Manifest(req.id, emptyList()), pair != null, true, false, c.tapped, false, folder)
                val pw = ask(prompt)
                if (!pw.accept) throw Declined("Declined")
                try { c.password(pw.password, false) } catch (_: Exception) { throw BadPassword() }
            }
            val m = c.receive<Manifest>(MAX_MANIFEST).validate(::normalize)
            require(m.id == req.id)
            require(pipe.link != Link.NFC || m.bytes <= NFC_LIMIT)
            if (!s.automatic(pair, m, req.password, req.plain)) {
                answer = ask(Offer(sender, m, pair != null, false, req.plain, c.tapped, s.until <= now(), folder))
                if (!answer.accept || (req.plain && !answer.plain)) {
                    c.send(Decision("deny")); throw Declined("Declined")
                }
            }
            val dest = if (m.kind != Content.FILES) File(store.home, "inbox/" + m.id)
                else File(answer?.destination?.ifBlank { folder } ?: folder)
            if (!dest.isDirectory && !dest.mkdirs()) throw SecurityException()
            dest.noLink()
            if (dest.usableSpace < m.bytes) { c.send(Decision("space")); throw Space() }
            val newPair = if (pair == null && answer?.remember == true) token() else ""
            c.send(Decision(if (req.plain) "accept-clear" else "accept", newPair))
            val secret = c.receive<String>(128).also { require(digestPattern.matches(it)) }
            val job = JobData(m, secret, sender, "", destination = dest.path, authorized = true,
                password = req.password, plain = req.plain, trust = pair?.secret ?: newPair)
            store.save(job)
            onAccepted(job)
            remember(sender, newPair)
            receive(c, job, "")
        }
    }
    private fun ask(prompt: Offer): Approval {
        offer.value = prompt
        return try { runBlocking { withTimeoutOrNull(150000) { prompt.reply.await() } ?: Approval(false) } }
        finally { offer.value = null }
    }
    private fun receive(c: Channel, j: JobData, key: String) {
        require(!j.plain || allowPlain(true, settings.value.allowClear, j.password, c.pipe.link))
        val sink = Sink(store, j)
        val cursor = sink.reconcile(::checkStop)
        val bits = BitSet().apply { cursor.ranges.forEach { set(it) } }
        c.send(Decision("ready", key, cursor.ranges.toList()), 2 * CHUNK)
        started = now()
        initial = cursor.done
        progress(j, cursor, c.pipe.link)
        val layout = j.manifest.items.flatMap { e -> e.chunks.indices.map { e to it } }
        while (true) {
            val n = c.input.readInt()
            if (n == CANCEL || n == PAUSE) throw Stopped(n == CANCEL)
            if (n == FINISH) break
            require(n in layout.indices)
            val (e, i) = layout[n]
            val data = c.readData(e.length(i), j.plain)
            if (n !in cursor.ranges) {
                sink.put(e, i, data)
                cursor.ack(n, data.size)
                bits.set(n)
                store.ranges(j.id, bits)
            } else require(data.hash() == e.chunks[i])
            c.output.writeInt(if (stop == 0) n else stop)
            c.output.flush()
            checkStop()
            progress(j, cursor, c.pipe.link)
        }
        require(cursor.ranges.size == layout.size)
        status.value = status.value.copy(phase = Phase.VERIFYING, message = "Verifying files")
        val files = sink.commit(::checkStop)
        val where = if (j.clip) {
            incoming.value = Payload(files.map(::File), j.manifest.kind)
            "Ready to copy or save"
        } else "Saved to " + onCommit(sink.job, files)
        store.finish(sink.job, files)
        status.value = Status(Phase.COMPLETE, where, cursor.done, j.manifest.bytes, id = j.id)
        runCatching { c.output.writeInt(FINISH); c.output.flush() }
    }

    override fun close() {
        open = false
        server.close()
        offer.value?.reply?.complete(Approval(false))
        runCatching { active?.close() }
        scope.cancel()
        discovery.close()
        store.close()
    }
}
