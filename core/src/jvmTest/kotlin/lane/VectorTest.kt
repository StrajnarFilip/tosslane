package lane

import java.io.File
import java.nio.ByteBuffer
import kotlin.test.*
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*

class VectorTest {
    @Test fun portableFixture() {
        val v = codec.parseToJsonElement(File("../docs/vectors.json").readText()).jsonObject
        fun field(name: String) = v.getValue(name).jsonPrimitive.content
        val m = codec.decodeFromJsonElement<Manifest>(v.getValue("manifest")).validate(::normalize)
        val bytes = codec.encodeToString(m).toByteArray()
        assertEquals(field("manifestFrameHex"),ByteBuffer.allocate(4+bytes.size).putInt(bytes.size).put(bytes).array().hex())
        assertEquals(m.items.first().sha256,"abc".toByteArray().hash())
        assertEquals(field("helloProof"),proof(field("pairKey"),"hello/"+field("binding")))
        assertEquals(field("sendProof"),proof(field("pairKey"),"send/"+field("binding")+m.id+"false"))
        assertEquals(field("finishHex"),ByteBuffer.allocate(4).putInt(FINISH).array().hex())
    }
}
