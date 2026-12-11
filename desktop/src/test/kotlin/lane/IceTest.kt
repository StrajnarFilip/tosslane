package lane

import java.io.File
import java.net.InetAddress
import java.nio.file.Files
import kotlin.test.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

class IceTest {
    @Test fun realDataChannel() = roundTrip(Link.ICE, Internet(enabled=true,metered=true))
    @Test fun turnRelay() {
        val server = System.getenv("TL_TEST_TURN")
        org.junit.Assume.assumeTrue(server != null)
        roundTrip(Link.RELAY, Internet(enabled=true,metered=true,allowRelay=true,turn=server!!,
            username=System.getenv("TL_TEST_USER"),credential=System.getenv("TL_TEST_PASSWORD")))
    }
    private fun roundTrip(link: Link, policy: Internet) = runBlocking {
        val root = Files.createTempDirectory("tlrtc").toFile().canonicalFile
        val folder = File(root,"received")
        fun engine(name: String) = Engine(Store(File(root,name)),folder,discover=false, bind=InetAddress.getLoopbackAddress()).also { engine ->
            engine.ice = DesktopIce()
            engine.configure { it.copy(internet=policy,preferred=link) }
        }
        engine("a").use { a -> engine("b").use { b ->
            val src = File(root, "test.bin")
            src.writeBytes(ByteArray(2*CHUNK+3).also(random::nextBytes))
            val peer = Peer(b.discovery.id.value,b.alias,listOf(Candidate("127.0.0.1",b.discovery.port)))
            val routes = mutableSetOf<Link?>()
            val watch = launch { a.status.collect { routes += it.link } }
            val send = a.send(Payload(listOf(src)),peer)!!
            withTimeout(75000) {
                b.offer.filterNotNull().first().reply.complete(Approval(true))
                send.join()
            }
            watch.cancel()
            assertEquals(Phase.COMPLETE,a.status.value.phase)
            assertTrue(link in routes, "Used routes $routes")
            assertEquals(src.readBytes().hash(),File(folder,src.name).readBytes().hash())
        } }
        root.deleteRecursively()
        Unit
    }
}
