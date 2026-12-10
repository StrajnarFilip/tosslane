package lane

import java.io.*
import java.net.InetAddress
import java.nio.file.Files
import kotlin.test.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

class RecoveryTest {
    private lateinit var root: File
    private lateinit var src: File
    private lateinit var folder: File
    private lateinit var a: Engine
    private lateinit var b: Engine
    private fun create(name: String, port: Int = 0) = Engine(Store(File(root,name)),folder,port,false,InetAddress.getByName("127.0.0.1"))
    private fun peer() = Peer(b.discovery.id.value,b.alias,listOf(Candidate("127.0.0.1",b.discovery.port)))
    @BeforeTest fun init() {
        root = Files.createTempDirectory("tl").toFile()
        folder = File(root,"downloads")
        src = File(root,"hello")
        src.writeText("Learning to share")
        a = create("a"); b = create("b")
    }
    @AfterTest fun done() { a.close(); b.close(); root.deleteRecursively() }
    private fun checkTransfer(block: suspend CoroutineScope.() -> Unit) = runBlocking {
        withTimeout(25000) { block() }
    }
    private suspend fun approve(remember: Boolean = false, clear: Boolean = false): Offer {
        val prompt = b.offer.filterNotNull().first()
        prompt.reply.complete(Approval(true,remember,plain=clear))
        return prompt
    }
    private suspend fun sent(j: Job) {
        j.join()
        assertEquals(Phase.COMPLETE,a.status.value.phase, a.status.value.message)
        while (b.pending.value.isNotEmpty() || b.history.value.isEmpty()) delay(15)
        delay(30)
    }
    private fun large() { src.writeBytes(ByteArray(3*CHUNK+21).also(random::nextBytes)) }
    @Test fun pairAutoAcceptForgetAndCollision() = checkTransfer {
        val s = a.send(Payload(listOf(src)),peer())!!
        assertFalse(approve(true).trusted)
        sent(s)
        assertEquals(a.settings.value.pairs,b.settings.value.pairs.map { it.copy(alias=b.alias) })
        sent(a.send(Payload(listOf(src)),peer())!!)
        assertEquals(src.readText(),File(folder,"hello (2)").readText())
        b.configure { it.copy(pairs=emptyList()) }
        val next = a.send(Payload(listOf(src)),peer())!!
        assertFalse(approve().trusted)
        sent(next)
    }
    @Test fun pauseRestartCorruptionAndReuse() = checkTransfer {
        large()
        val writes = mutableListOf<Int>()
        b.onDurable = { n,_ -> if (n == 1) b.pause() }
        val s = a.send(Payload(listOf(src)),peer())!!
        approve()
        s.join()
        assertEquals(Phase.PAUSED,a.status.value.phase)
        delay(150)
        val partial = b.store.jobs().single()
        RandomAccessFile(File(partial.stage(),src.name),"rw").use { it.writeBytes("bad") }
        val port = b.discovery.port
        a.close(); b.close()
        a = create("a"); b = create("b",port)
        b.onDurable = { n,_ -> writes += n }
        b.resume(partial.id)!!.join()
        sent(a.resume(partial.id)!!)
        assertEquals(listOf(0,2,3),writes)
        assertEquals(src.readBytes().hash(),File(folder,src.name).readBytes().hash())
    }
    @Test fun lostAckAndFinalAck() = checkTransfer {
        large()
        val writes = mutableListOf<Int>()
        b.onDurable = { n,pipe -> writes += n; if (writes.size == 1) pipe.close() }
        b.onFinal = { it.close() }
        val s = a.send(Payload(listOf(src)),peer())!!
        approve()
        sent(s)
        assertEquals(listOf(0,1,2,3),writes)
        assertEquals(1,folder.listFiles()!!.size)
        assertEquals(1,b.store.history().size)
        assertTrue(b.store.jobs().isEmpty())
    }
    @Test fun changedSourceDespiteSameMetadata() = checkTransfer {
        large()
        b.onDurable = { _,_ -> b.pause() }
        val s = a.send(Payload(listOf(src)),peer())!!
        approve(); s.join()
        val time = src.lastModified()
        RandomAccessFile(src,"rw").use { f -> val byte = f.read(); f.seek(0); f.write(byte xor 1) }
        src.setLastModified(time)
        a.resume(a.store.jobs().single().id)!!.join()
        assertTrue(a.status.value.message.contains("Source changed"))
    }
    @Test fun rejectionAndCancellation() = checkTransfer {
        val first = a.send(Payload(listOf(src)),peer())!!
        b.offer.filterNotNull().first().reply.complete(Approval(false))
        first.join()
        assertEquals(Phase.FAILED,a.status.value.phase)
        assertTrue(a.store.jobs().isEmpty())
        delay(100)
        large()
        b.onDurable = { _,_ -> b.cancel() }
        val send = a.send(Payload(listOf(src)),peer())!!
        approve()
        send.join()
        delay(100)
        assertTrue(folder.listFiles().isNullOrEmpty())
        assertTrue(a.store.jobs().isEmpty() && b.store.jobs().isEmpty())
    }
    @Test fun oneTimeTicketAndPassword() = checkTransfer {
        val t = b.discovery.ticket()
        val s = a.send(Payload(listOf(src)),peer().copy(bootstrap=t.key),"horse battery")!!
        val o = b.offer.filterNotNull().first()
        assertTrue(o.password && o.authenticated)
        o.reply.complete(Approval(true,password="horse battery"))
        b.offer.filterNotNull().first { !it.password }.reply.complete(Approval(true))
        sent(s)
        assertTrue(b.settings.value.pairs.isEmpty())
        assertTrue(b.discovery.redeem().isEmpty())
        val bad = a.send(Payload(listOf(src)),peer(),"wrong")!!
        b.offer.filterNotNull().first().reply.complete(Approval(true,password="secret"))
        bad.join()
        assertEquals(Phase.FAILED,a.status.value.phase)
        assertEquals(1,folder.listFiles()!!.size)
    }
    @Test fun clipboardPrivateAndSanitized() = checkTransfer {
        val p = clipText(File(root,"private"),"<script>oops()</script><b>Hi</b><img src='https://evil'>",true)
        val s = a.send(p,peer())!!
        approve(); s.join()
        assertEquals("<b>Hi</b>",b.incoming.value!!.files.first().readText())
        assertTrue(a.store.history().isEmpty() && b.store.history().isEmpty())
        assertFalse(folder.exists())
    }
    @Test fun plainRequiresBoth() = checkTransfer {
        a.configure { it.copy(allowClear=true) }
        a.send(Payload(listOf(src)),peer(),plain=true)!!.join()
        assertEquals(Phase.FAILED,a.status.value.phase)
        b.configure { it.copy(allowClear=true) }
        delay(100)
        val s = a.send(Payload(listOf(src)),peer(),plain=true)!!
        assertTrue(approve(clear=true).plain)
        sent(s)
        assertEquals(src.readText(),File(folder,"hello").readText())
    }
    @Test fun filesystemDefenses() {
        val m = prepare(listOf(src),Content.FILES) { _,_ -> }.first
        val j = JobData(m,token(),"alias","",destination=folder.path)
        val sink = Sink(a.store,j)
        Files.createSymbolicLink(File(sink.stage,src.name).toPath(),src.toPath())
        assertFails { sink.reconcile {} }
        assertEquals("Learning to share",src.readText())
        assertFails { Manifest(m.id,listOf(m.items.first().copy(path="Å"),m.items.first().copy(path="A\u030a"))).validate(::normalize) }
    }
    @Test fun authenticatedUpgrade() = switch(true)
    @Test fun unavailableUpgradeKeepsStream() = switch(false)
    private fun switch(available: Boolean) = checkTransfer {
        large()
        val primary = peer().routes.single()
        val seen = mutableListOf<Link>()
        b.onDurable = { _,pipe -> seen += pipe.link }
        var attempts = 0
        var migrate = true
        a.switchPolicy = { _,_,_,_ -> migrate.also { migrate = false } }
        a.dial = { target ->
            if (target.link == Link.RFCOMM) {
                java.net.ServerSocket(0,1,InetAddress.getLoopbackAddress()).use { listener ->
                    val client = java.net.Socket("127.0.0.1",listener.localPort)
                    b.accept(Tcp(listener.accept(),Link.RFCOMM))
                    Tcp(client,Link.RFCOMM)
                }
            } else {
                if (attempts++ == 0 || !available) throw IOException("Injected link down")
                dialTcp(target)
            }
        }
        val s = a.send(Payload(listOf(src)),peer().copy(routes=listOf(primary,primary.copy(link=Link.RFCOMM))))!!
        approve()
        sent(s)
        assertEquals(4,seen.size)
        assertEquals(Link.RFCOMM,seen.first())
        assertEquals(if (available) Link.IP else Link.RFCOMM,seen.last())
        assertEquals(src.readBytes().hash(),File(folder,src.name).readBytes().hash())
    }
    @Test fun crashBetweenMoveAndJournal() {
        val m = prepare(listOf(src),Content.FILES) { _,_ -> }.first
        val j = JobData(m,token(),"alias","",destination=folder.path,committing=true,names=mapOf("hello" to "hello"))
        val sink = Sink(a.store,j)
        src.copyTo(File(folder,"hello"))
        a.store.save(j)
        val c = sink.reconcile {}
        assertEquals(m.bytes,c.done)
        sink.commit {}
        assertEquals(listOf("hello"),folder.list()!!.toList())
    }
    @Test fun tamperedVaultAndChangedCredential() = checkTransfer {
        val s = a.send(Payload(listOf(src)),peer())!!
        approve(true); sent(s)
        a.configure { it.copy(pairs = listOf(Trust(b.alias,token()))) }
        val request = a.send(Payload(listOf(src)),peer())!!
        assertFalse(approve(false).trusted)
        sent(request)
        val settings = File(a.store.home,"settings.bin")
        val encrypted = settings.readBytes()
        encrypted[20] = (encrypted[20].toInt() xor 1).toByte()
        settings.writeBytes(encrypted)
        assertFails { a.store.settings() }
    }
    @Test fun insufficientStorageAndRepeatedChunk() {
        val m = prepare(listOf(src),Content.FILES) { _,_ -> }.first
        val j = JobData(m,token(),"alias","",destination=folder.path)
        val sink = Sink(a.store,j) { 0 }
        assertFailsWith<Space> { sink.reconcile {} }
        repeat(2) { sink.put(m.items[0],0,src.readBytes()) }
        assertFails { sink.put(m.items[0],0,ByteArray(src.length().toInt())) }
        assertEquals(m.bytes,sink.reconcile {}.done)
        assertEquals(src.readText(),File(sink.commit {}.single()).readText())
    }
    @Test fun experimentalLimitOverTestPipe() = checkTransfer {
        for (e in listOf(a,b)) e.configure { it.copy(enabled=setOf(Link.NFC)) }
        a.dial = {
            java.net.ServerSocket(0,1,InetAddress.getLoopbackAddress()).use { listener ->
                val client = java.net.Socket("127.0.0.1",listener.localPort)
                b.accept(Tcp(listener.accept(),Link.NFC))
                Tcp(client,Link.NFC)
            }
        }
        val peer = peer().copy(routes=listOf(Candidate("tap",1,Link.NFC)))
        src.writeBytes(ByteArray(NFC_LIMIT).also(random::nextBytes))
        val j = a.send(Payload(listOf(src)),peer)!!
        approve()
        sent(j)
        assertEquals(src.readBytes().hash(),File(folder,src.name).readBytes().hash())
        src.appendBytes(byteArrayOf(0))
        a.send(Payload(listOf(src)),peer)!!.join()
        assertEquals(Phase.FAILED,a.status.value.phase)
        assertEquals(1,folder.listFiles()!!.size)
    }
}
