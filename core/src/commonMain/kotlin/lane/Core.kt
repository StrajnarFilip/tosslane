package lane

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

const val VERSION = 1
const val CHUNK = 1024 * 1024
const val MAX_MANIFEST = 12 * CHUNK
const val MAX_ITEMS = 4096
const val MAX_CHUNKS = 131072
const val NFC_LIMIT = 4096
val codec = Json { encodeDefaults = true }
private val reserved = Regex("""(?i)(con|prn|aux|nul|com[1-9¹²³]|lpt[1-9¹²³])""")
val digestPattern = Regex("[0-9a-f]{64}")
val idPattern = Regex("[0-9a-f]{32}")

fun safePath(path: String): String {
    require(path.length in 1..2048)
    val parts = path.split('/')
    require(parts.size <= 64)
    for (part in parts) {
        require(part.isNotBlank() && part.encodeToByteArray(throwOnInvalidSequence = true).size <= 240)
        require(part.last() !in ". " && !reserved.matches(part.substringBefore('.').trimEnd()))
        require(part.none { it.isISOControl() || it in "\\:*?\"<>|\u2028\u2029" ||
            it in '\u202a'..'\u202e' || it in '\u2066'..'\u2069' })
    }
    return path
}

enum class Content { FILES, TEXT, HTML, IMAGE, REFERENCES }
enum class Visibility { EVERYONE, TRUSTED, HIDDEN }
enum class Phase { IDLE, PREPARING, CONNECTING, WAITING, TRANSFERRING, VERIFYING, PAUSED, RETRYING, FAILED, COMPLETE, CANCELLED }
enum class Link { IP, DIRECT, HOTSPOT, RFCOMM, BLE, NFC, ICE, RELAY }

@Serializable
data class Entry(val path: String, val size: Long = 0, val directory: Boolean = false,
                 val sha256: String = "", val chunks: List<String> = emptyList()) {
    fun length(i: Int): Int {
        require(i in chunks.indices)
        return minOf(CHUNK.toLong(), size - i.toLong() * CHUNK).toInt()
    }
}

@Serializable
data class Manifest(val id: String, val items: List<Entry>, val kind: Content = Content.FILES,
                    val version: Int = VERSION, val chunkSize: Int = CHUNK) {
    val bytes get() = items.sumOf { it.size }
    fun validate(normalize: (String) -> String = { it }): Manifest {
        require(version == VERSION && chunkSize == CHUNK && idPattern.matches(id))
        require(items.size in 1..MAX_ITEMS)
        val names = mutableSetOf<String>()
        val dirs = mutableSetOf<String>()
        var count = 0L
        for (e in items) {
            val path = safePath(e.path)
            require(names.add(normalize(path).uppercase().lowercase()))
            require('/' !in path || path.substringBeforeLast('/') in dirs)
            require(e.size in 0..MAX_CHUNKS.toLong() * CHUNK)
            if (e.directory) {
                require(e.size == 0L && e.chunks.isEmpty() && e.sha256.isEmpty())
                dirs += path
            } else {
                require(digestPattern.matches(e.sha256))
                require(e.chunks.size.toLong() == (e.size + CHUNK - 1) / CHUNK)
                count += e.chunks.size
                require(count <= MAX_CHUNKS && e.chunks.all(digestPattern::matches))
            }
        }
        if (kind in listOf(Content.HTML, Content.TEXT, Content.IMAGE)) {
            require(items.size == 1 && !items[0].directory)
            require(bytes <= if (kind == Content.IMAGE) 32L * CHUNK else 2L * CHUNK)
        }
        return this
    }
}

@Serializable
data class Trust(val alias: String, val secret: String, val auto: Boolean = true)

@Serializable
data class Settings(val visibility: Visibility = Visibility.EVERYONE, val until: Long = 0,
                    val auto: Boolean = true, val pairs: List<Trust> = emptyList(),
                    val destination: String = "", val allowClear: Boolean = false,
                    val enabled: Set<Link> = setOf(Link.IP, Link.DIRECT, Link.HOTSPOT, Link.RFCOMM, Link.BLE),
                    val preferred: Link? = null, val background: Boolean = false, val login: Boolean = false) {
    fun visible(now: Long) = if (until > now) Visibility.EVERYONE else visibility
    fun canOffer(pair: Trust?, now: Long) = when (visible(now)) {
        Visibility.HIDDEN -> false
        Visibility.TRUSTED -> pair != null
        else -> true
    }
    fun automatic(pair: Trust?, m: Manifest, password: Boolean, clear: Boolean) =
        pair?.auto == true && auto && m.kind == Content.FILES && !password && !clear
}

@Serializable
data class Candidate(val address: String, val port: Int, val link: Link = Link.IP, val bind: String = "")
data class Peer(val id: String, val alias: String, val routes: List<Candidate>, val bootstrap: String = "")
data class Estimate(val route: Candidate, val setupMs: Long, val bytesPerSecond: Long,
                    val reliability: Double = 1.0, val disruptive: Boolean = false) {
    fun cost(bytes: Long) = (setupMs + bytes * 1000.0 / bytesPerSecond.coerceAtLeast(1) +
        if (disruptive) 15000 else 0) / reliability.coerceIn(.05, 1.0)
}

fun ranked(routes: List<Estimate>, bytes: Long, settings: Settings) =
    routes.filter { it.route.link in settings.enabled }
        .sortedWith(compareBy<Estimate> { settings.preferred != null && it.route.link != settings.preferred }
            .thenBy { it.cost(bytes) })

fun upgrade(current: Estimate, next: Estimate, remaining: Long, sinceSwitch: Long) =
    sinceSwitch > 15000 && next.cost(remaining) + 3000 < current.cost(remaining) * .7
fun backoff(attempt: Int) = minOf(30000L, 600L shl attempt.coerceIn(0, 6))
fun allowPlain(requested: Boolean, accepted: Boolean, password: Boolean, link: Link) =
    requested && accepted && !password && link != Link.ICE && link != Link.RELAY

data class Status(val phase: Phase = Phase.IDLE, val message: String = "", val done: Long = 0,
                  val total: Long = 0, val rate: Long = 0, val id: String = "", val link: Link? = null) {
    val active get() = phase in listOf(Phase.PREPARING, Phase.CONNECTING, Phase.WAITING, Phase.TRANSFERRING, Phase.VERIFYING, Phase.RETRYING)
    val eta get() = if (rate > 0 && total > done) (total - done + rate - 1) / rate else null
}

// The receiver is authoritative. An ack lost after fsync must not cause another write.
class Cursor(val manifest: Manifest, verified: Set<Int>) {
    val ranges = verified.toMutableSet()
    var done = 0L
        private set
    init {
        var i = 0
        for (e in manifest.items) for (j in e.chunks.indices) if (i++ in ranges) done += e.length(j)
        require(ranges.all { it in 0 until i })
    }
    fun ack(index: Int, length: Int) {
        if (ranges.add(index)) done += length
    }
}

@Serializable
data class Hello(val id: String, val alias: String, val proofs: List<String>,
                 val version: Int = VERSION, val maxChunk: Int = CHUNK, val maxOffer: Int = MAX_MANIFEST,
                 val features: Set<String> = setOf("sha256", "resume", "jpake", "plain"))
@Serializable
data class Request(val id: String, val alias: String, val proof: String = "", val resume: Boolean = false,
                   val password: Boolean = false, val plain: Boolean = false, val cancel: Boolean = false)
@Serializable
data class Decision(val action: String, val pair: String = "", val verified: List<Int> = emptyList())
