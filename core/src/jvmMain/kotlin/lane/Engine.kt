package lane

import java.io.*
import java.net.*
import java.util.BitSet
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.serialization.encodeToString

data class Approval(val accept: Boolean, val remember: Boolean = false, val destination: String = "",
                    val password: String = "", val plain: Boolean = false)
data class Offer(val alias: String, val manifest: Manifest, val trusted: Boolean,
                 val password: Boolean, val plain: Boolean, val authenticated: Boolean,
                 val remember: Boolean, val destination: String,
                 val reply: CompletableDeferred<Approval> = CompletableDeferred(), val browser: Boolean = false)
data class Payload(val files: List<File>, val kind: Content = Content.FILES, val preview: String = "")
class Stopped(val cancel: Boolean) : IOException()
class WrongPeer : IOException()
class BadPassword : IOException()


class Engine(val store: Store, val defaultFolder: File, port: Int = 0, discover: Boolean = true,
             bind: InetAddress? = null) : Closeable {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val server = ServerSocket(port, 8, bind)
    val discovery = Discovery(scope, server.localPort, discover)
    val settings = MutableStateFlow(store.settings())
    val status = MutableStateFlow(Status())
    val offer = MutableStateFlow<Offer?>(null)
    val browserCode = MutableStateFlow<BrowserCode?>(null)
    var webBluetooth: ((BrowserLink) -> Pair<String,Closeable>?)? = null
    @Volatile private var web: BrowserLink? = null
    val plainActive = MutableStateFlow(false)
    val incoming = MutableStateFlow<Payload?>(null)
    val pending = MutableStateFlow(store.jobs())
    val history = MutableStateFlow(store.history())
    val alias get() = aliasOf(discovery.id.value)
    val folder get() = settings.value.destination.ifEmpty { defaultFolder.path }
    var ice: Ice? = null
    var dial: (Candidate) -> Pipe = ::dialTcp
    internal var onDurable: (Int, Pipe) -> Unit = { _, _ -> }
    internal var onFinal: (Pipe) -> Unit = {}
    var onAccepted: (JobData) -> Unit = {}
    var onCommit: (JobData, List<String>) -> String = { _, files -> files.first() }
    var onSendComplete: (JobData) -> Unit = {}
    var onPublished: (List<String>) -> Unit = {}
    private val busy = AtomicBoolean()
    @Volatile private var stop = 0
    @Volatile var open = true
    @Volatile private var active: Pipe? = null
    @Volatile private var migration: CompletableFuture<Pipe>? = null
    internal var switchPolicy: (Estimate, Estimate, Long, Long) -> Boolean = ::upgrade
    private var started = 0L
    private var initial = 0L
    private var lastProbe = 0L
    private val iceFailed = mutableSetOf<String>()
    private val speeds = mutableMapOf<Candidate, Long>()
    private val failures = mutableMapOf<Candidate, Int>()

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
                val incoming = Tcp(sock)
                if (migration?.complete(incoming) != true) accept(incoming)
            }
        }
    }
    @Synchronized fun configure(update: (Settings) -> Settings) {
        val s = update(settings.value)
        store.save(s)
        settings.value = s
    }
    private fun updateLabel(pair: Trust?, number: String) {
        if (pair != null && pair.alias != number) configure { s ->
            s.copy(pairs = s.pairs.map { if (it.secret == pair.secret) it.copy(alias = number) else it })
        }
    }
    private fun remember(name: String, key: String) {
        if (key.isEmpty()) return
        require(digestPattern.matches(key))
        configure { it.copy(pairs = (listOf(Trust(name, key)) + it.pairs.filter { p -> p.secret != key }).take(64)) }
    }
    fun clearHistory() { store.clear(); history.value = emptyList() }
    private fun refresh() { pending.value = store.jobs(); history.value = store.history() }
    private fun checkStop() { if (stop != 0) throw Stopped(stop == CANCEL) }
    private fun routeLabel(link: Link) = when (link) {
        Link.RELAY -> " • Internet relay"
        Link.ICE -> " • Direct WebRTC"
        else -> ""
    }
    private fun progress(j: JobData, cursor: Cursor, link: Link) {
        val elapsed = (now() - started).coerceAtLeast(1)
        val rate = (cursor.done - initial) * 1000 / elapsed
        val label = (if (j.sending) "Sending to " else "Receiving from ") + j.alias +
            if (j.plain) " • Unencrypted file bytes" else routeLabel(link)
        status.value = Status(Phase.TRANSFERRING, label,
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
                        if (cancel) discard(saved) else store.save(saved.copy(paused = saved.paused || stop == PAUSE))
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
                    if (saved != null && !saved.authorized && (e is BadPassword ||
                        (e is Declined && !saved.needsTicket))) discard(saved)
                    status.value = Status(Phase.FAILED, message, id = id)
                }
            } finally {
                offer.value = null
                runCatching { pipe?.close() }
                active = null
                plainActive.value = false
                try { refresh() } finally { busy.set(false) }
            }
        }
    }
    private fun signal(code: Int) {
        stop = code
        offer.value?.reply?.complete(Approval(false))
        val pipe = active ?: return
        scope.launch {
            delay(3000)
            if (active === pipe && stop == code) runCatching { pipe.close() }
        }
    }
    fun browser(payload: Payload? = null, localTest: Boolean = false) = runLocked {
        status.value = Status(Phase.WAITING,"Waiting for browser")
        val link = BrowserLink(scope,alias,Link.IP in settings.value.enabled,localTest)
        web = link
        val radio = if (Link.BLE in settings.value.enabled) runCatching { webBluetooth?.invoke(link) }.getOrNull() else null
        try {
            val code = link.code(radio?.first.orEmpty())
            if (code.ips.isEmpty() && radio == null)
                throw Declined("Connect to a local network or enable Bluetooth and try again.")
            browserCode.value = code
            webTransfer(link,payload,::checkStop,::ask)
        } catch (ex: Exception) {
            link.reply(WebMessage("error",error=when(ex) {
                is Declined, is Space -> ex.message.orEmpty()
                is Stopped -> "Transfer stopped."
                else -> "Transfer could not be verified. Pair again."
            }))
            throw ex
        } finally {
            browserCode.value = null
            web = null
            link.close()
            if (radio != null) scope.launch {
                if (link.bluetooth) delay(5000)
                runCatching { radio.second.close() }
            }
        }
    }
    fun pause() = signal(PAUSE)
    fun cancel(id: String = status.value.id) {
        if (busy.get() && id == status.value.id) {
            signal(CANCEL)
        } else if (idPattern.matches(id)) runLocked {
            val j = store.job(id) ?: return@runLocked
            if (j.sending && j.authorized) runCatching { transmit(j, "", "", true) }
            discard(j)
            status.value = Status(Phase.CANCELLED, "Cancelled")
        }
    }
    private fun discard(j: JobData) {
        if (!j.sending && File(j.destination).noLink().isDirectory) eraseTree(j.stage())
        if (j.sending && j.clip) j.sourceRoots().map(::File).filter { it.parentFile?.parentFile == File(store.home, "outbox") }.forEach(::eraseTree)
        store.remove(j)
    }
    fun send(payload: Payload, peer: Peer, password: String = "", plain: Boolean = false): Job? = runLocked {
        require(!plain || allowPlain(true, settings.value.allowClear, password.isNotEmpty(), Link.IP))
        plainActive.value = plain
        status.value = Status(Phase.PREPARING, "Preparing files")
        val (m, files) = prepare(payload.files, payload.kind) { done, total ->
            checkStop()
            status.value = Status(Phase.PREPARING, "Checking files", done, total)
        }
        require(peer.routes.none { it.link == Link.NFC } || nfcAllowed(m.bytes))
        checkStop()
        val j = JobData(m, token(), peer.alias, peer.id, files, peer.routes, needsTicket = peer.bootstrap.isNotEmpty(), password = password.isNotEmpty(), plain = plain)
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
            if (!j.authorized && j.needsTicket) throw Declined("Pairing expired. Start again with a new code or tap.")
            verifySources(j) { checkStop(); status.value = status.value.copy(done = it) }
            transmit(j, "", password)
        }
    }
    private fun routes(j: JobData): List<Estimate> {
        val nearby = discovery.peers.value.filter { it.id == j.peer || j.authorized }.flatMap { it.routes }
        return ranked((j.routes + nearby).distinct().map {
            val speed = when (it.link) { Link.RFCOMM -> 100000L; Link.BLE -> 18000L; else -> 20000000L }
            val setup = when (it.link) { Link.DIRECT -> 5500L; Link.RFCOMM -> 1800L; Link.BLE -> 550L; else -> 100L }
            Estimate(it,setup,speeds[it]?.coerceAtLeast(1) ?: speed,1.0 / (1 + (failures[it] ?: 0)))
        }, j.manifest.bytes, settings.value)
    }
    private fun transmit(first: JobData, key: String, password: String, cancel: Boolean = false) {
        plainActive.value = first.plain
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
                    val pipe = try { dial(estimate.route) } catch (ex: SecurityException) {
                        last = IOException(ex)
                        continue
                    }
                    pipe.use {
                        active = pipe
                        val c = Channel(pipe, false, if (saved.authorized) "" else key)
                        outgoing(c, saved, password, estimate, cancel)
                    }
                    failures.remove(estimate.route)
                    return
                } catch (e: IOException) {
                    if (e is Stopped || e is Declined || e is Changed || e is BadPassword) throw e
                    failures[estimate.route] = ((failures[estimate.route] ?: 0) + 1).coerceAtMost(10)
                    last = e
                    checkStop()
                } finally { active = null }
            }
            if (cancel || ++attempt > 5 || (store.job(first.id)?.authorized != true && key.isNotEmpty())) throw last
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
        require(hello.proofs.size <= 64 && (!j.password || "jpake" in hello.features) &&
            (!j.plain || "plain" in hello.features) && (!j.authorized || "resume" in hello.features))
        val pair = settings.value.pairs.find { p ->
            val expected = proof(p.secret, "hello/" + c.binding)
            hello.proofs.any { matches(it, expected) }
        }
        if (!j.authorized) updateLabel(pair, hello.alias)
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
            if (d.action == "inbox") throw Declined("Recipient still has a clipboard item to review.")
            if (d.action == "space") throw Declined("Receiver is out of space. Choose another folder and try again.")
            if (d.action != if (j.plain) "accept-clear" else "accept") throw Declined("Offer declined")
            require(!j.plain || allowPlain(true, settings.value.allowClear, j.password, c.pipe.link))
            if (d.pair.isNotEmpty()) remember(hello.alias, d.pair)
            j = j.copy(authorized = true, alias = hello.alias, peer = hello.id, trust = pair?.secret ?: d.pair)
            store.save(j)
            c.send(j.secret)
            d = c.receive(2 * CHUNK)
        }
        if (d.action != "ready") throw Declined("Receiver unavailable. Check free space and resume.")
        val settings = settings.value
        val policy = settings.internet
        val slow = c.pipe.link in listOf(Link.BLE, Link.RFCOMM) && j.manifest.bytes > 3L * CHUNK
        val mode = when {
            j.plain || j.id in iceFailed || ice?.permitted(policy) != true -> "local"
            settings.preferred == Link.RELAY && d.relay && policy.valid(true) -> "turn"
            (settings.preferred == Link.ICE || slow) && d.ice && policy.valid(false) -> "ice"
            else -> "local"
        }
        c.send(mode)
        dataChannel(c, j, mode, true) { actual -> sendBytes(actual,j,d,estimate) }
    }
    private fun dataChannel(control: Channel, j: JobData, mode: String, caller: Boolean, run: (Channel) -> Unit) {
        if (mode == "local") return run(control)
        require(!j.plain && mode in setOf("ice","turn"))
        val relay = mode == "turn"
        val policy = settings.value.internet
        require(ice?.permitted(policy) == true && policy.valid(relay))
        val key = proof(j.secret, "upgrade/" + control.binding + j.id)
        status.value = Status(Phase.CONNECTING, if (relay) "Connecting via relay" else "Connecting directly", id = j.id)
        try {
            val data = checkNotNull(ice).connect(control,caller,policy,relay)
            data.use {
                val session = Channel(it,!caller,key) { key }
                require(session.tapped)
                run(session)
            }
        } catch (ex: Exception) {
            if (ex is Stopped || ex is Changed) throw ex
            iceFailed.add(j.id)
            throw IOException(ex)
        } catch (_: LinkageError) {
            iceFailed.add(j.id)
            throw IOException("WebRTC unavailable")
        }
    }
    private fun sendBytes(c: Channel, j: JobData, d: Decision, estimate: Estimate) {
        val cursor = Cursor(j.manifest, d.verified.toSet())
        val bits = BitSet().apply { cursor.ranges.forEach { set(it) } }
        started = now()
        initial = cursor.done
        progress(j, cursor, c.pipe.link)
        for ((global,chunk) in cursor.layout.withIndex()) {
            val index = chunk.file
            val entry = j.manifest.items[index]
            val i = chunk.index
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
            if (c.pipe.link in listOf(Link.BLE, Link.RFCOMM) && now() - lastProbe > 15000) {
                val next = routes(j).firstOrNull { it.route.link == Link.IP }
                if (next != null && settings.value.preferred == null && switchPolicy(estimate.copy(bytesPerSecond = status.value.rate), next,
                        j.manifest.bytes - cursor.done, now() - started)) {
                    lastProbe = now()
                    val replacement = migrate(c,j,next.route)
                    if (replacement != null) {
                        replacement.pipe.use {
                            active = it
                            sendBytes(replacement,j,Decision("ready",verified=cursor.ranges.toList()),next)
                        }
                        return
                    }
                }
            }
        }
        cursor.control(if (stop == 0) FINISH else stop)
        c.output.writeInt(if (stop == 0) FINISH else stop)
        c.output.flush()
        checkStop()
        status.value = status.value.copy(phase = Phase.VERIFYING, message = "Verifying on " + j.alias)
        val done = c.input.readInt()
        if (done == PAUSE || done == CANCEL) throw Stopped(done == CANCEL)
        require(done == FINISH)
        cursor.committed()
        if (c.pipe is DataPipe) runCatching { c.send("received") }
        complete(j)
    }
    // Keep the old control channel open until both sides have authenticated
    // the new route. An unreachable or impersonated endpoint cannot force a switch.
    private fun migrate(old: Channel, j: JobData, target: Candidate?): Channel? {
        val key = proof(j.secret,"migrate/" + old.binding + j.id)
        val listener = if (target == null) CompletableFuture<Pipe>().also { migration = it } else null
        var fresh: Pipe? = null
        try {
            old.output.writeInt(MIGRATE)
            old.output.flush()
            if (target != null) require(old.input.readInt() == MIGRATE)
            val replacement = try {
                fresh = if (target == null) listener!!.get(6,TimeUnit.SECONDS) else dial(target)
                Channel(fresh, target == null,key) { key }.also { require(it.tapped) }
            } catch (_: Exception) { null }
            old.send(replacement != null)
            val agreed = old.receive<Boolean>(16)
            if (!agreed || replacement == null) return null
            fresh = null
            return replacement
        } finally {
            migration = null
            fresh?.close()
        }
    }
    private fun complete(j: JobData) {
        store.finish(j, j.sourceRoots())
        if (j.clip) j.sourceRoots().map(::File).filter { it.parentFile?.parentFile == File(store.home, "outbox") }.forEach(::eraseTree)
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
        require(idPattern.matches(req.id) && deviceNumber.matches(req.alias))
        fun valid(key: String) = matches(req.proof, proof(key, "send/" + c.binding + req.id + req.cancel))
        val old = store.job(req.id)
        if (req.resume) {
            val receipt = store.receipts().find { it.id == req.id }
            if (receipt != null) {
                c.send(Decision("complete", proof(receipt.key, c.binding)))
                return@runLocked
            }
            if (old == null || old.sending || !old.authorized || !valid(old.secret) ||
                old.plain != req.plain || old.password != req.password) throw WrongPeer()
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
            val sender = req.alias
            updateLabel(pair, sender)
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
            if (m.kind != Content.FILES && incoming.value != null) {
                c.send(Decision("inbox")); throw Declined("Copy or save the previous clipboard first.")
            }
            require(pipe.link != Link.NFC || nfcAllowed(m.bytes))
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
        plainActive.value = j.plain
        val sink = Sink(store, j)
        val cursor = sink.reconcile(::checkStop)
        val bits = BitSet().apply { cursor.ranges.forEach { set(it) } }
        val p = settings.value.internet
        val canUse = !j.plain && ice?.permitted(p) == true
        c.send(Decision("ready", key, cursor.ranges.toList(), canUse && p.valid(false), canUse && p.valid(true)), 2 * CHUNK)
        val mode = c.receive<String>(32)
        dataChannel(c,j,mode,false) { actual -> receiveBytes(actual,j,sink,cursor,bits) }
    }
    private fun receiveBytes(c: Channel, j: JobData, sink: Sink, cursor: Cursor, bits: BitSet) {
        started = now()
        initial = cursor.done
        progress(j, cursor, c.pipe.link)

        while (true) {
            val n = c.input.readInt()
            if (n < 0) cursor.control(n)
            if (n == CANCEL || n == PAUSE) throw Stopped(n == CANCEL)
            if (n == FINISH) break
            if (n == MIGRATE) {
                require(c.pipe.link in listOf(Link.BLE,Link.RFCOMM))
                val replacement = migrate(c,j,null) ?: continue
                replacement.pipe.use {
                    active = it
                    receiveBytes(replacement,j,sink,cursor,bits)
                }
                return
            }
            require(n in cursor.layout.indices)
            val chunk = cursor.layout[n]
            val e = j.manifest.items[chunk.file]
            val i = chunk.index
            val data = c.readData(e.length(i), j.plain)
            if (n !in cursor.ranges) {
                sink.put(e, i, data)
                cursor.ack(n, data.size)
                bits.set(n)
                store.ranges(j.id, bits)
                onDurable(n, c.pipe)
            } else require(data.hash() == e.chunks[i])
            c.output.writeInt(if (stop == 0) n else stop)
            c.output.flush()
            checkStop()
            progress(j, cursor, c.pipe.link)
        }
        check(cursor.state == StreamState.VERIFYING)
        status.value = status.value.copy(phase = Phase.VERIFYING, message = "Verifying files")
        val files = sink.commit(::checkStop)
        val where = if (j.clip) {
            if (j.manifest.kind == Content.HTML) {
                val html = File(files.single())
                durable(html, cleanHtml(html.readText()).toByteArray())
            }
            incoming.value = Payload(files.map(::File), j.manifest.kind)
            "Ready to copy or save"
        } else "Saved to " + onCommit(sink.job, files)
        store.finish(sink.job, files)
        cursor.committed()
        if (!j.clip) runCatching { onPublished(files) }
        onFinal(c.pipe)
        status.value = Status(Phase.COMPLETE, where, cursor.done, j.manifest.bytes, id = j.id)
        runCatching {
            c.output.writeInt(FINISH); c.output.flush()
            if (c.pipe is DataPipe) { c.pipe.timeout(3000); c.receive<String>(64) }
        }
    }

    override fun close() {
        open = false
        web?.close()
        server.close()
        offer.value?.reply?.complete(Approval(false))
        runCatching { active?.close() }
        scope.cancel()
        discovery.close()
        store.close()
    }
}
