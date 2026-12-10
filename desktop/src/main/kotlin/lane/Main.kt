package lane

import java.io.File
import java.net.InetAddress
import kotlin.system.exitProcess
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

fun main(args: Array<String>) {
    val home = File(System.getenv("TOSSLANE_HOME") ?: (System.getProperty("user.home") + "/.tosslane")).absoluteFile
    val folder = File(System.getenv("TOSSLANE_DOWNLOADS") ?: (System.getProperty("user.home") + "/Downloads/TossLane")).absoluteFile
    val local = System.getenv("TOSSLANE_LOOPBACK") == "1"
    val engine = Engine(Store(home, DesktopKey), folder, System.getenv("TOSSLANE_PORT")?.toInt() ?: 0,
        !local, if (local) InetAddress.getByName("127.0.0.1") else null)
    if (args.isEmpty() || args.first() == "--send") {
        desktop(engine, args.drop(1).map { File(it).absoluteFile })
        return
    }
    val result = engine.use { runBlocking { cli(engine, args.toList()) } }
    exitProcess(result)
}

private fun password() = System.console()?.readPassword("Password ")?.concatToString() ?: error("A terminal is required")
suspend fun cli(e: Engine, args: List<String>): Int = coroutineScope {
    val watch = launch {
        e.status.collect { s ->
            if (s.phase != Phase.IDLE) println(s.phase.name + " " + s.message + " " + s.done + "/" + s.total)
        }
    }
    val answers = launch(Dispatchers.IO) {
        e.offer.filterNotNull().collect { o ->
            if (o.password) { o.reply.complete(Approval(true, password = password())); return@collect }
            println("From " + o.alias + " • " + o.manifest.items.size + " items • " + o.manifest.bytes + " bytes")
            o.manifest.items.forEach { println("  " + it.path) }
            println("Save to " + o.destination)
            if (o.plain) println("Warning — file contents will be exposed on this network")
            println("Accept? [y]es and remember / [o]nce / [n]o")
            val ans = readlnOrNull()?.lowercase()
            o.reply.complete(Approval(ans == "y" || ans == "o", ans == "y", plain = o.plain && ans == "o"))
        }
    }
    val result = try {
        when (args.first()) {
            "receive" -> {
                println("Listening " + e.alias + " " + e.discovery.port)
                println("Pending " + e.pending.value.joinToString { it.id })
                if ("--once" in args) e.status.first { it.phase in listOf(Phase.COMPLETE, Phase.FAILED, Phase.PAUSED, Phase.CANCELLED) }
                else awaitCancellation()
            }
            "discover" -> {
                delay(7500)
                e.discovery.peers.value.forEach { println(it.alias + "  " + it.id) }
            }
            "send" -> {
                val target = args[1]
                val peer = if (target.startsWith("loopback:") && System.getenv("TOSSLANE_LOOPBACK") == "1")
                    Peer("", "local test", listOf(Candidate("127.0.0.1", target.substringAfter(':').toInt())))
                else withTimeout(20000) {
                    e.discovery.peers.map { list -> list.singleOrNull { it.id == target || it.alias == target } }.filterNotNull().first()
                }
                val files = args.drop(2).filterNot { it == "--password" }.map { File(it).absoluteFile }
                checkNotNull(e.send(Payload(files), peer, if ("--password" in args) password() else "")).join()
            }
            "list" -> e.pending.value.forEach { println(it.id + if (it.sending) " outgoing" else " incoming") }
            "resume" -> {
                val j = e.pending.value.first { it.id == args[1] }
                checkNotNull(e.resume(j.id, if (j.password && !j.authorized) password() else "")).join()
                if (!j.sending) e.status.first { it.phase == Phase.COMPLETE || it.phase == Phase.FAILED }
            }
            "cancel" -> { e.cancel(args[1]); e.status.first { it.phase == Phase.CANCELLED } }
            else -> println("tosslane [discover | receive [--once] | send ALIAS FILE... [--password] | list | resume ID | cancel ID]")
        }
        if (e.status.value.phase == Phase.FAILED) 1 else 0
    } finally { answers.cancel(); watch.cancel() }
    result
}
