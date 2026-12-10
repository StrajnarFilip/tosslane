package lane

import java.io.*
import java.net.*
import java.nio.file.Files
import kotlinx.coroutines.*

// A second Explorer/desktop invocation reuses the profile's existing window.
// Files are only selected. The user must still choose a recipient.
object Launch {
    private fun path(home: File) = File(home, "window")
    fun forward(home: File, files: List<File>): Boolean = runCatching {
        val lines = path(home).noLink().readLines()
        require(lines.size == 2 && digestPattern.matches(lines[1]) && files.size <= MAX_ITEMS)
        Socket().use { s ->
            s.connect(InetSocketAddress(InetAddress.getLoopbackAddress(),lines[0].toInt()),400)
            s.soTimeout = 1000
            val key = lines[1]
            val input = DataInputStream(s.getInputStream())
            val out = DataOutputStream(s.getOutputStream())
            val challenge = token(16)
            out.writeUTF(challenge)
            check(matches(input.readUTF(),proof(key,"window/$challenge")))
            out.writeUTF(proof(key,"select/$challenge"))
            out.writeInt(files.size)
            files.forEach { out.writeUTF(it.absolutePath) }
            input.readBoolean()
        }
    }.getOrDefault(false)
    fun listen(e: Engine, receive: (List<File>) -> Unit): Closeable {
        val listener = ServerSocket(0,2,InetAddress.getLoopbackAddress())
        val file = path(e.store.home)
        val key = token()
        durable(file,(listener.localPort.toString() + "\n" + key).toByteArray())
        e.scope.launch {
            while (isActive && !listener.isClosed) runCatching {
                listener.accept().use { s ->
                    s.soTimeout = 1000
                    val input = DataInputStream(s.getInputStream())
                    val out = DataOutputStream(s.getOutputStream())
                    val challenge = input.readUTF()
                    require(idPattern.matches(challenge))
                    out.writeUTF(proof(key,"window/$challenge"))
                    require(matches(input.readUTF(),proof(key,"select/$challenge")))
                    val count = input.readInt()
                    require(count in 0..MAX_ITEMS)
                    val paths = List(count) { File(input.readUTF()) }
                    receive(paths)
                    out.writeBoolean(true)
                }
            }
        }
        return Closeable { listener.close(); Files.deleteIfExists(file.toPath()) }
    }
}
