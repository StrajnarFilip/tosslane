package lane

import android.nfc.Tag
import android.nfc.cardemulation.HostApduService
import android.nfc.tech.IsoDep
import android.os.Bundle
import java.io.*
import kotlinx.coroutines.*

private val selectAid = byteArrayOf(0,0xa4.toByte(),4,0,9,0xf0.toByte(),84,79,83,83,76,65,78,69,0)
private val ok = byteArrayOf(0x90.toByte(),0)
private val denied = byteArrayOf(0x69,0x85.toByte())
private const val FRAME = 200
private class TapPipe : Pipe {
    override val link = Link.NFC
    override val input = PipedInputStream(65536)
    val fromRadio = PipedOutputStream(input)
    val toRadio = PipedInputStream(65536)
    override val output = PipedOutputStream(toRadio)
    @Volatile var closed = false
    override fun timeout(ms: Int) {}
    fun outgoing(): ByteArray {
        val n = minOf(FRAME, toRadio.available())
        return if (n == 0) byteArrayOf() else ByteArray(n).also { DataInputStream(toRadio).readFully(it) }
    }
    override fun close() { closed = true; output.close(); fromRadio.close() }
}

class TapService : HostApduService() {
    private var data = byteArrayOf()
    private var pipe: TapPipe? = null
    override fun processCommandApdu(cmd: ByteArray, extras: Bundle?): ByteArray {
        val phone = (application as PhoneApp).phone
        val e = phone.engine
        if (!phone.foreground.value || phone.selection.value != null || e.settings.value.visible(now()) == Visibility.HIDDEN) return denied
        return try {
            when {
                cmd.contentEquals(selectAid) -> {
                    data = phone.links.ticket().encode().toByteArray()
                    val tiny = if (Link.NFC in e.settings.value.enabled) 1 else 0
                    byteArrayOf((data.size / 256).toByte(),data.size.toByte(),tiny.toByte()) + ok
                }
                cmd.size >= 5 && cmd[1].toInt() == 1 -> {
                    val off = (cmd[2].toInt() and 255) * FRAME
                    data.copyOfRange(off,minOf(data.size,off+FRAME)) + ok
                }
                cmd.size >= 5 && cmd[1].toInt() == 2 && Link.NFC in e.settings.value.enabled -> {
                    val p = pipe ?: TapPipe().also {
                        pipe = it
                        phone.note.value = "Hold phones together until the transfer finishes."
                        e.accept(it)
                    }
                    if (cmd.size > 5 && !p.closed) p.fromRadio.write(cmd,5,cmd.size-5)
                    p.outgoing() + ok
                }
                else -> denied
            }
        } catch (_: Exception) { denied }
    }
    override fun onDeactivated(reason: Int) { pipe?.close(); pipe = null; data = byteArrayOf() }
}

fun readTap(phone: Phone, tag: Tag) {
    val iso = IsoDep.get(tag) ?: return
    val payload = phone.selection.value ?: return
    phone.attempt("Tap interrupted. Bring phones together again or scan the QR code.") {
        iso.use {
            it.connect()
            it.timeout = 3000
            fun exchange(cmd: ByteArray): ByteArray {
                val res = iso.transceive(cmd)
                require(res.size >= 2 && res.takeLast(2) == ok.toList())
                return res.copyOf(res.size-2)
            }
            val header = exchange(selectAid)
            val length = (header[0].toInt() and 255) * 256 + (header[1].toInt() and 255)
            require(length in 1..4096)
            val data = ByteArrayOutputStream()
            for (i in 0 until (length+FRAME-1)/FRAME)
                data.write(exchange(byteArrayOf(0x80.toByte(),1,i.toByte(),0,0)))
            val ticket = decodeTicket(data.toByteArray().decodeToString())
            val only = header[2].toInt() == 1 && Link.NFC in phone.engine.settings.value.enabled &&
                payload.files.all(File::isFile) && payload.files.sumOf { f -> f.length() } <= NFC_LIMIT
            if (!only) {
                phone.note.value = "Paired • You can move the phones apart."
                phone.engine.scope.launch(Dispatchers.Main) { phone.picked(ticket) }
            } else {
                phone.note.value = "Hold the phones together through approval and verification."
                val p = TapPipe()
                phone.links.tap = p
                try {
                    phone.send(ticket.peer().copy(routes = listOf(Candidate("tap",1,Link.NFC))))
                    val deadline = now() + 150000
                    while (!p.closed && now() < deadline) {
                        val send = p.outgoing()
                        val receive = exchange(byteArrayOf(0x80.toByte(),2,0,0,send.size.toByte()) + send)
                        if (receive.isNotEmpty()) p.fromRadio.write(receive)
                        if (send.isEmpty() && receive.isEmpty()) Thread.sleep(18)
                    }
                    phone.note.value = "You can move the phones apart."
                } finally { p.close(); phone.links.tap = null }
            }
        }
    }
}
