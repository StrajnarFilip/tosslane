package lane

import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import org.jsoup.Jsoup
import org.jsoup.safety.Safelist

fun cleanHtml(html: String) = Jsoup.clean(html, Safelist.none().addTags(
    "p","br","em","b","i","u","strong","s","ol","ul","li","pre","code","blockquote","a"
).addAttributes("a", "href").addProtocols("a", "href", "http", "https"))
fun plainText(html: String) = Jsoup.parse(html).text()
fun clipText(dir: File, text: String, rich: Boolean): Payload {
    val body = if (rich) cleanHtml(text) else text
    require(body.toByteArray().size <= 2 * CHUNK)
    val file = File(dir.privateDir(), if (rich) "Clipboard.html" else "Clipboard.txt")
    file.writeText(body)
    return Payload(listOf(file), if (rich) Content.HTML else Content.TEXT,
        (if (rich) plainText(body) else body).take(300))
}
fun Payload.description() = preview.ifBlank {
    when (kind) {
        Content.TEXT -> files.first().readText().take(300)
        Content.HTML -> plainText(cleanHtml(files.first().readText())).take(300)
        else -> files.take(5).joinToString { it.name } + if (files.size > 5) " + " + (files.size - 5) else ""
    }
}

abstract class Surface(val engine: Engine) {
    val selection = MutableStateFlow<Payload?>(null)
    val note = MutableStateFlow("")
    val ticket = MutableStateFlow<Ticket?>(null)
    val recipient = MutableStateFlow<Peer?>(null)
    val password = MutableStateFlow("")
    val clear = MutableStateFlow(false)
    val page = MutableStateFlow("home")
    val consent = MutableStateFlow<Pair<String, () -> Unit>?>(null)
    open val touch = false
    open val scanLabel = "Read QR image"
    open val canHost = false
    open val canJoin = false
    open val destination get() = engine.folder
    fun spool() = File(engine.store.home, "outbox/" + token(16)).privateDir()
    abstract fun choose(directory: Boolean)
    abstract fun chooseDestination()
    abstract fun readClipboard()
    abstract fun copy(payload: Payload)
    abstract fun scan()
    open fun qrImage() = scan()
    open fun showCode() { ticket.value = engine.discovery.ticket() }
    open fun host() {}
    open fun radios() {}
    open fun login(enable: Boolean) {}
    open fun picked(t: Ticket) { send(t.peer()) }
    fun send(peer: Peer) {
        val p = selection.value ?: return
        if (engine.send(p, peer, password.value, clear.value) != null) {
            selection.value = null
            recipient.value = null
            password.value = ""
            clear.value = false
            page.value = "home"
        }
    }
    fun select(payload: Payload) {
        if (!engine.status.value.active) engine.status.value = Status()
        note.value = ""
        selection.value = payload
        page.value = "home"
    }
    fun attempt(message: String, action: () -> Unit) {
        try { action() } catch (_: Exception) { note.value = message }
    }
    open fun save(payload: Payload) {
        engine.scope.launch {
            attempt("Could not save. Check the folder and available space.") {
                val folder = File(engine.folder)
                folder.mkdirs()
                folder.noLink()
                payload.files.forEach { src ->
                    val file = File(folder, unique(src.name) { File(folder, it).exists() })
                    if (src.isDirectory) check(src.copyRecursively(file, overwrite = false))
                    else Files.copy(src.noLink().toPath(), file.toPath())
                }
                note.value = "Saved to " + folder.path
                engine.incoming.value = null
            }
        }
    }
}
