package lane

import java.io.*
import java.nio.ByteBuffer
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicBoolean

interface Ice {
    fun permitted(policy: Internet): Boolean
    fun connect(signal: Channel, caller: Boolean, policy: Internet, relay: Boolean): Pipe
}

// Callbacks run on the WebRTC network/signalling threads. Never wait on those
// threads or retain native ByteBuffers past the callback.
class DataPipe(relay: Boolean) : Pipe {
    override val link = if (relay) Link.RELAY else Link.ICE
    val opened = CompletableFuture<Unit>()
    val gathered = CompletableFuture<Unit>()
    private val packets = ArrayBlockingQueue<ByteArray>(512)
    private val closed = AtomicBoolean()
    @Volatile private var timeout = 180000
    lateinit var transmit: (ByteBuffer) -> Unit
    lateinit var buffered: () -> Long
    var dispose: () -> Unit = {}
    fun deliver(buf: ByteBuffer) {
        if (buf.remaining() !in 1..16384 || !packets.offer(ByteArray(buf.remaining()).also { buf.get(it) })) end()
    }
    fun end() { packets.offer(ByteArray(0)); opened.completeExceptionally(IOException()) }
    override fun timeout(ms: Int) { timeout = ms }
    override val input = object : InputStream() {
        var bytes = ByteArrayInputStream(ByteArray(0))
        override fun read(): Int {
            val b = ByteArray(1)
            return if (read(b,0,1) == 1) b[0].toInt() and 255 else -1
        }
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            if (bytes.available() == 0) {
                val next = packets.poll(timeout.toLong(),TimeUnit.MILLISECONDS) ?: throw IOException("ICE timeout")
                if (next.isEmpty()) return -1
                bytes = ByteArrayInputStream(next)
            }
            return bytes.read(b,off,len)
        }
    }
    override val output = object : OutputStream() {
        override fun write(b: Int) = write(byteArrayOf(b.toByte()),0,1)
        override fun write(bytes: ByteArray, off: Int, len: Int) {
            val deadline = now() + timeout
            var pos = 0
            while (pos < len) {
                while (this@DataPipe.buffered() > 512 * 1024) {
                    if (closed.get() || now() >= deadline) throw IOException()
                    Thread.sleep(3)
                }
                val n = minOf(16384,len-pos)
                if (closed.get()) throw IOException()
                transmit(ByteBuffer.allocateDirect(n).apply { put(bytes,off+pos,n); flip() })
                pos += n
            }
        }
    }
    override fun close() { if (closed.compareAndSet(false,true)) { end(); dispose() } }
}

fun <T> CompletableFuture<T>.awaitRtc(): T = get(20,TimeUnit.SECONDS)

fun rtcHandshake(signal: Channel, pipe: DataPipe, caller: Boolean,
                 local: () -> String, remote: (String) -> Unit): Pipe {
    try {
        if (caller) {
            signal.send(local(), 256 * 1024)
            remote(signal.receive(256 * 1024))
        } else {
            remote(signal.receive(256 * 1024))
            signal.send(local(), 256 * 1024)
        }
        pipe.opened.awaitRtc()
        return pipe
    } catch (ex: Exception) { pipe.close(); throw IOException(ex) }
}
