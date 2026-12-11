package lane

import java.io.*
import java.net.*
import java.util.concurrent.*
import kotlinx.coroutines.*

// Platform helpers own their radio handles. Stdout is a private control pipe,
// never an event log. The bulk socket also requires a fresh local capability.
object Radio {
    val windows = System.getProperty("os.name").startsWith("Windows")
    val native = File(System.getProperty("tosslane.native") ?: if (windows) "packaging/windows/native" else "packaging/linux")
    private val helper get() = File(native, if (windows) "LaneBridge.exe" else "radio.py")
    private var child: Process? = null
    private var commands: PrintWriter? = null
    @Volatile private var outgoing: CompletableFuture<Pipe>? = null
    fun start(e: Engine) {
        if (!helper.isFile || System.getenv("TOSSLANE_LOOPBACK") == "1") return
        e.dial = { route ->
            if (route.link == Link.RFCOMM || route.link == Link.BLE) {
                if (!route.address.matches(Regex("(?:[a-fA-F0-9]{2}:){5}[a-fA-F0-9]{2}"))) throw IOException()
                val command = if (route.link == Link.BLE) {
                    if (windows || route.port !in 128..255) throw IOException()
                    "le ${route.address} ${route.port}"
                } else "connect ${route.address}"
                val result = CompletableFuture<Pipe>()
                outgoing = result
                try {
                    (commands ?: throw IOException()).println(command)
                    result.get(15000,TimeUnit.MILLISECONDS)
                } catch (ex: Exception) { throw IOException(ex) }
                finally { outgoing = null }
            } else dialTcp(route)
        }
        e.scope.launch {
            var last = ""
            while (isActive) {
                val s = e.settings.value
                val id = if (s.visible(now()) == Visibility.HIDDEN) "-" else e.discovery.id.value
                val config = if (Link.BLE in s.enabled || Link.RFCOMM in s.enabled)
                    "$id " + (Link.BLE in s.enabled) + " " + (Link.RFCOMM in s.enabled) else ""
                if (config != last && !e.status.value.active) {
                    stop()
                    last = config
                    if (config.isNotBlank()) runCatching {
                        val args = if (windows) listOf(helper.path) else listOf("/usr/bin/python3","-u",helper.path)
                        val p = ProcessBuilder(args + config.split(" ")).redirectError(ProcessBuilder.Redirect.DISCARD).start()
                        child = p
                        commands = PrintWriter(p.outputStream,true)
                        launch { read(p,e) }
                    }
                }
                delay(1500)
            }
        }
    }
    private fun read(process: Process, e: Engine) {
        runCatching {
            process.inputStream.bufferedReader().forEachLine { line ->
                val fields = line.split(" ")
                when (fields.first()) {
                    "peer" -> e.discovery.found(fields[1],Candidate(fields[2],1,Link.RFCOMM))
                    "le-peer" -> fields.getOrNull(3)?.toIntOrNull()?.takeIf { it in 128..255 }?.let {
                        e.discovery.found(fields[1],Candidate(fields[2],it,Link.BLE))
                    }
                    "failed" -> outgoing?.completeExceptionally(IOException())
                    "incoming", "outgoing" -> {
                        val socket = Socket("127.0.0.1", fields[1].toInt())
                        socket.getOutputStream().write(fields[2].toByteArray())
                        val pipe = Tcp(socket, if (fields.getOrNull(3) == "le") Link.BLE else Link.RFCOMM)
                        if (fields.first() == "incoming") e.accept(pipe)
                        else if (outgoing?.complete(pipe) != true) pipe.close()
                    }
                }
            }
        }
    }
    fun stop() {
        commands?.close()
        child?.let { if (!it.waitFor(1, TimeUnit.SECONDS)) it.destroy() }
        commands = null; child = null
    }
}
