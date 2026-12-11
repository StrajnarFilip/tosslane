package lane

import java.awt.datatransfer.*
import java.awt.image.BufferedImage
import java.io.File
import java.net.InetAddress
import java.nio.file.Files
import javax.imageio.ImageIO
import kotlin.test.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

class ClipboardTest {
    @Test fun copyOnlyOnAction() = runBlocking {
        val root = Files.createTempDirectory("clipboard").toFile().canonicalFile
        fun node(name: String) = Engine(Store(File(root,name)),File(root,"out"),discover=false,bind=InetAddress.getByName("127.0.0.1"))
        try {
            node("a").use { a -> node("b").use { b ->
                val clip = Clipboard("isolated")
                val host = DesktopHost(b,clip)
                val peer = Peer(b.discovery.id.value,b.alias,listOf(Candidate("127.0.0.1",b.discovery.port)))
                val png = File(root,"white.png")
                ImageIO.write(BufferedImage(3,3,BufferedImage.TYPE_INT_ARGB),"png",png)
                val ref = File(root,"reference").apply { writeText("reference bytes") }
                val cases = listOf(
                    clipText(File(root,"one"),"hello",false),
                    clipText(File(root,"two"),"https://example.org/",false),
                    clipText(File(root,"three"),"<b>safe</b><script>bad()</script>",true),
                    Payload(listOf(png), Content.IMAGE),
                    Payload(listOf(ref), Content.REFERENCES)
                )
                for (p in cases) {
                    clip.setContents(StringSelection("untouched"),null)
                    val task = a.send(p,peer)!!
                    withTimeout(12000) {
                        val offer = b.offer.filterNotNull().first()
                        assertEquals("untouched",clip.getData(DataFlavor.stringFlavor))
                        offer.reply.complete(Approval(true,remember=true))
                        task.join()
                        val received = b.incoming.filterNotNull().first()
                        assertEquals("untouched",clip.getData(DataFlavor.stringFlavor))
                        host.copy(received)
                        when (p.kind) {
                            Content.TEXT -> assertEquals(p.files.single().readText(),clip.getData(DataFlavor.stringFlavor))
                            Content.HTML -> {
                                assertEquals("<b>safe</b>",clip.getData(DataFlavor.fragmentHtmlFlavor))
                                assertEquals("safe",clip.getData(DataFlavor.stringFlavor))
                            }
                            Content.IMAGE -> assertEquals(3,(clip.getData(DataFlavor.imageFlavor) as BufferedImage).width)
                            Content.REFERENCES -> {
                                val file = (clip.getData(DataFlavor.javaFileListFlavor) as List<*>).single() as File
                                assertNotEquals(ref,file)
                                assertEquals(ref.readText(),file.readText())
                            }
                            else -> error("Unexpected payload")
                        }
                        host.readClipboard()
                        assertEquals(p.kind, host.selection.value?.kind)
                        assertTrue(a.store.history().isEmpty() && b.store.history().isEmpty())
                    }
                    delay(70)
                }
            } }
        } finally { root.deleteRecursively() }
        Unit
    }
}
