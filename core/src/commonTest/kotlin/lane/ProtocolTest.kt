package lane

import kotlin.test.*

class ProtocolTest {
    private val empty = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"
    private val id = "0".repeat(32)
    private fun file(path: String) = Entry(path, sha256 = empty)
    @Test fun deviceNumbers() {
        assertEquals("000042", aliasOf("544f535300000000002a123456780000"))
        assertEquals("000000", aliasOf("544f53530000000f4240123456780000"))
        assertEquals("002342", numericLabel("002342"))
        assertTrue(deviceNumber.matches(numericLabel("Old device")))
        listOf("12345", "1234567", "１２３４５６", "123 456", "Green Jay 38").forEach {
            assertFalse(deviceNumber.matches(it))
        }
    }
    @Test fun hostileNames() {
        listOf("", "/", "a/..", ".", "../foo", "/abs", "C:/escape", "a\\b", "x:fork", "a//b",
            "a\u0000", "NUL", "cOm1.txt", "CON .txt", "Lpt²", "trailing.", "trailing ", "m\u202eoc").
            forEach { assertFails(it) { safePath(it) } }
        assertEquals("文書/旅 😀",safePath("文書/旅 😀"))
    }
    @Test fun manifestRules() {
        fun bad(vararg entries: Entry) = assertFails { Manifest(id,entries.toList()).validate() }
        bad(file("a"),file("A"))
        bad(file("a"),file("a/b"))
        bad(file("a/b"))
        bad(file("a").copy(size = -1))
        bad(file("a").copy(size = Long.MAX_VALUE))
        bad(file("a").copy(size = 1))
        bad(file("a").copy(sha256 = "no"))
        bad(Entry("a",directory=true,size=4))
        assertFails { Manifest(id,listOf(file("a")),version = 0).validate() }
        Manifest(id,listOf(Entry("旅",directory=true),file("旅/name"))).validate()
    }
    @Test fun largeAndDuplicateAck() {
        val n = 4097
        val size = 4294967297L
        val e = Entry("large",size,false,empty,List(n) { empty })
        val m = Manifest(id,listOf(e)).validate()
        assertEquals(1,e.length(n-1))
        val c = Cursor(m, (0 until n-1).toSet())
        c.ack(n-1,1); c.ack(n-1,1)
        assertEquals(size,c.done)
        assertFails { Cursor(m,setOf(n)) }
    }
    @Test fun timedVisibilityAndTrust() {
        val trusted = Trust("alias","key")
        val p = Settings(Visibility.HIDDEN,until=500)
        assertTrue(p.canOffer(null,499))
        assertFalse(p.canOffer(trusted,500))
        assertFalse(Settings(Visibility.TRUSTED).canOffer(null,0))
        val m = Manifest(id,listOf(file("a")))
        assertTrue(p.automatic(trusted,m,false,false))
        assertFalse(p.automatic(null,m,false,false))
        assertFalse(p.automatic(trusted,m.copy(kind=Content.HTML),false,false))
        assertFalse(p.automatic(trusted,m,true,false))
        assertFalse(p.automatic(trusted.copy(auto=false),m,false,false))
    }
    @Test fun noDowngrade() {
        for (link in Link.entries) {
            assertFalse(allowPlain(true,false,false,link))
            assertFalse(allowPlain(false,true,false,link))
            assertFalse(allowPlain(true,true,true,link))
            assertEquals(link !in listOf(Link.RELAY,Link.ICE),allowPlain(true,true,false,link))
        }
        assertFalse(Internet().valid(false))
        assertFalse(Internet(enabled=true).valid(true))
    }
    @Test fun routesAndHysteresis() {
        val ble = Estimate(Candidate("a",1,Link.BLE),1,12000)
        val ip = Estimate(Candidate("b",2),1800,10000000)
        assertEquals(ble,ranked(listOf(ip,ble),200,Settings()).first())
        assertEquals(ip,ranked(listOf(ip,ble),1000000,Settings()).first())
        assertTrue(upgrade(ble,ip,1000000,20000))
        assertFalse(upgrade(ble,ip,1000000,10000))
        assertFalse(upgrade(ble,ip,500,20000))
        assertEquals(30000L,backoff(99))
    }
    @Test fun protocolBoundsAndTransitions() {
        assertFalse(nfcAllowed(-1))
        assertTrue(nfcAllowed(4096))
        assertFalse(nfcAllowed(4097))
        assertFails { checkStructure("[[[[[[[[[]]]]]]]]]".encodeToByteArray()) }
        assertFails { checkStructure("0,".repeat(180000).encodeToByteArray()) }
        val c = Cursor(Manifest(id,listOf(Entry("a",4,false,empty,listOf(empty)))),emptySet())
        assertFails { c.control(FINISH) }
        assertFails { c.ack(0,2) }
        c.ack(0,4)
        c.control(MIGRATE)
        c.control(FINISH)
        c.committed()
        assertEquals(StreamState.COMMITTED,c.state)
        assertFails { c.control(CANCEL) }
    }
}
