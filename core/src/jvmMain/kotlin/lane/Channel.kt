package lane

import java.io.*
import java.math.BigInteger
import java.net.*
import java.security.MessageDigest
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlinx.serialization.encodeToString
import org.bouncycastle.crypto.agreement.jpake.*
import org.bouncycastle.tls.*
import org.bouncycastle.tls.crypto.impl.bc.BcTlsCrypto

fun proof(secret: String, challenge: String): String {
    val mac = Mac.getInstance("HmacSHA256")
    mac.init(SecretKeySpec(secret.toByteArray(), "HmacSHA256"))
    return mac.doFinal(challenge.toByteArray()).hex()
}
fun matches(a: String, b: String) = MessageDigest.isEqual(a.toByteArray(), b.toByteArray())

interface Pipe : Closeable {
    val input: InputStream
    val output: OutputStream
    val link: Link
    fun timeout(ms: Int)
}
class Tcp(private val socket: Socket, override val link: Link = Link.IP) : Pipe {
    init { socket.tcpNoDelay = true; socket.soTimeout = 10000 }
    override val input = socket.getInputStream()
    override val output = socket.getOutputStream()
    override fun timeout(ms: Int) { socket.soTimeout = ms }
    override fun close() = socket.close()
}

fun literal(address: String): InetAddress {
    require(address.substringBefore('%').let {
        if (':' in it) it.matches(Regex("[0-9a-fA-F:.]+"))
        else it.split('.').let { parts -> parts.size == 4 && parts.all { v -> v.toIntOrNull() in 0..255 } }
    })
    return InetAddress.getByName(address)
}
fun dialTcp(route: Candidate): Pipe {
    val sock = Socket()
    try {
        val ip = literal(route.address)
        if (route.bind.isNotEmpty()) {
            val local = literal(route.bind)
            if (!onLink(ip,local)) throw IOException("Off-link address")
            sock.bind(InetSocketAddress(local, 0))
        } else if (!ip.isLoopbackAddress && addresses().none { onLink(ip,it) }) throw IOException("No direct route")
        sock.connect(InetSocketAddress(ip, route.port), 2800)
        return Tcp(sock, route.link)
    } catch (e: Exception) { sock.close(); throw e }
}

private val suite = intArrayOf(CipherSuite.TLS_ECDHE_PSK_WITH_CHACHA20_POLY1305_SHA256)
private const val OPEN = "TossLane/1 unauthenticated discovery"
private val identity = "TossLane/1".toByteArray()

// Use a full ECDHE handshake even for one-time visitors. The public OPEN label
// provides no authentication. HMAC/J-PAKE proofs below are bound to this exact TLS session.
class Channel(val pipe: Pipe, server: Boolean, secret: String = "", bootstrap: () -> String = { "" }) {
    private val tls: TlsProtocol
    val binding: String
    val tapped: Boolean
    val input: DataInputStream
    val output: DataOutputStream
    init {
        pipe.timeout(10000)
        val crypto = BcTlsCrypto(random)
        var channel = ""
        if (server) {
            val marker = pipe.input.read()
            require(marker == 0 || marker == 1)
            tapped = marker == 1
            val key = if (tapped) bootstrap().also { require(digestPattern.matches(it)) } else OPEN
            tls = TlsServerProtocol(pipe.input, pipe.output)
            tls.accept(object : PSKTlsServer(crypto, object : TlsPSKIdentityManager {
                override fun getHint(): ByteArray? = null
                override fun getPSK(id: ByteArray) = if (identity.contentEquals(id)) key.toByteArray() else null
            }) {
                override fun getSupportedCipherSuites() = suite.clone()
                override fun notifyHandshakeComplete() {
                    super.notifyHandshakeComplete()
                    channel = context.exportKeyingMaterial("EXPORTER-TossLane-v1", null, 32).hex()
                }
            })
        } else {
            tapped = secret.isNotEmpty()
            pipe.output.write(if (tapped) 1 else 0)
            pipe.output.flush()
            tls = TlsClientProtocol(pipe.input, pipe.output)
            tls.connect(object : PSKTlsClient(crypto, identity, secret.ifEmpty { OPEN }.toByteArray()) {
                override fun getSupportedCipherSuites() = suite.clone()
                override fun notifyHandshakeComplete() {
                    super.notifyHandshakeComplete()
                    channel = context.exportKeyingMaterial("EXPORTER-TossLane-v1", null, 32).hex()
                }
            })
        }
        binding = channel.also { require(it.isNotEmpty()) }
        input = DataInputStream(tls.inputStream)
        output = DataOutputStream(tls.outputStream)
        pipe.timeout(180000)
    }
    inline fun <reified T> send(value: T, max: Int = 65536) {
        val bytes = codec.encodeToString(value).toByteArray()
        require(bytes.size in 1..max)
        output.writeInt(bytes.size)
        output.write(bytes)
        output.flush()
    }
    inline fun <reified T> receive(max: Int = 65536): T {
        val size = input.readInt()
        require(size in 1..max)
        return codec.decodeFromString(ByteArray(size).also(input::readFully).also(::checkStructure).decodeToString(throwOnInvalidSequence = true))
    }
    fun chunk(index: Int, data: ByteArray, plain: Boolean) {
        output.writeInt(index)
        output.flush()
        val stream = if (plain) pipe.output else output
        stream.write(data)
        stream.flush()
    }
    fun readData(n: Int, plain: Boolean): ByteArray =
        ByteArray(n).also { (if (plain) DataInputStream(pipe.input) else input).readFully(it) }

    fun password(value: String, sender: Boolean) {
        require(value.isNotBlank() && value.length <= 512)
        val local = if (sender) "send/" else "receive/"
        val remote = if (sender) "receive/" else "send/"
        val p = JPAKEParticipant(local + binding, value.toCharArray())
        fun exchange(vararg values: BigInteger): List<BigInteger> {
            send(values.map { it.toString(16) })
            val peer = receive<List<String>>(8192)
            require(peer.size == values.size && peer.all { it.length in 1..770 })
            return peer.map { BigInteger(it, 16) }
        }
        val one = p.createRound1PayloadToSend()
        val a = exchange(one.gx1, one.gx2, *one.knowledgeProofForX1, *one.knowledgeProofForX2)
        p.validateRound1PayloadReceived(JPAKERound1Payload(remote + binding, a[0], a[1],
            arrayOf(a[2], a[3]), arrayOf(a[4], a[5])))
        val two = p.createRound2PayloadToSend()
        val b = exchange(two.a, *two.knowledgeProofForX2s)
        p.validateRound2PayloadReceived(JPAKERound2Payload(remote + binding, b[0], arrayOf(b[1], b[2])))
        val key = p.calculateKeyingMaterial()
        val c = exchange(p.createRound3PayloadToSend(key).macTag)
        p.validateRound3PayloadReceived(JPAKERound3Payload(remote + binding, c.single()), key)
    }
}
