package lane

import java.io.*
import java.nio.file.*
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.PosixFilePermissions
import java.security.*
import java.text.Normalizer
import javax.crypto.*
import javax.crypto.spec.*
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString

val random = SecureRandom()
fun token(n: Int = 32) = ByteArray(n).also(random::nextBytes).hex()
private const val HEX = "0123456789abcdef"
fun ByteArray.hex() = buildString(size * 2) {
    for (b in this@hex) { append(HEX[b.toInt() ushr 4 and 15]); append(HEX[b.toInt() and 15]) }
}
fun digest() = MessageDigest.getInstance("SHA-256")
fun ByteArray.hash() = digest().digest(this).hex()
fun normalize(s: String): String = Normalizer.normalize(s, Normalizer.Form.NFC)
fun File.noLink(): File {
    val a = Files.readAttributes(toPath(), BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
    require(!a.isSymbolicLink && !a.isOther && (a.isRegularFile || a.isDirectory))
    require(canonicalFile == absoluteFile) { "Unsafe location" }
    return this
}
fun File.privateDir(): File {
    if (!isDirectory) check(mkdirs() || isDirectory)
    noLink()
    if (FileSystems.getDefault().supportedFileAttributeViews().contains("posix"))
        Files.setPosixFilePermissions(toPath(), PosixFilePermissions.fromString("rwx------"))
    return this
}

fun durable(file: File, bytes: ByteArray) {
    val temp = File.createTempFile(".new-", ".tmp", file.parentFile)
    try {
        FileOutputStream(temp).use { it.write(bytes); it.fd.sync() }
        Files.move(temp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        runCatching { java.nio.channels.FileChannel.open(file.parentFile!!.toPath()).use { it.force(true) } }
    } finally { temp.delete() }
}

@Serializable
data class JobData(val manifest: Manifest, val secret: String, val alias: String, val peer: String,
                   val sources: List<String> = emptyList(), val routes: List<Candidate> = emptyList(),
                   val destination: String = "", val names: Map<String, String> = emptyMap(),
                   val published: Set<String> = emptySet(), val committing: Boolean = false,
                   val authorized: Boolean = false, val paused: Boolean = false, val stagingId: String = token(16),
                   val needsTicket: Boolean = false, val password: Boolean = false, val plain: Boolean = false, val trust: String = "") {
    val sending get() = sources.isNotEmpty()
    val id get() = manifest.id
    val clip get() = manifest.kind != Content.FILES
}
@Serializable
data class Receipt(val id: String, val key: String)
@Serializable
data class Past(val id: String, val title: String, val alias: String, val bytes: Long,
                val sent: Boolean, val files: List<String>, val at: Long)

interface KeyProvider { fun key(home: File): SecretKey }
object FileKey : KeyProvider {
    override fun key(home: File): SecretKey {
        val f = File(home, "vault.key")
        if (!f.exists()) durable(f, ByteArray(32).also(random::nextBytes))
        return SecretKeySpec(f.noLink().readBytes(), "AES")
    }
}

class Store(val home: File, provider: KeyProvider = FileKey) : Closeable {
    private val lock = RandomAccessFile(File(home.privateDir(), "instance.lock"), "rw").channel
    private val lease = checkNotNull(lock.tryLock()) { "TossLane is already running with this profile" }
    private val key = provider.key(home)
    private fun file(name: String) = File(home, "$name.bin")
    @Synchronized fun write(name: String, value: String) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key)
        cipher.updateAAD(name.toByteArray())
        durable(file(name), cipher.iv + cipher.doFinal(value.toByteArray()))
    }
    @Synchronized fun read(name: String): String? {
        val path = file(name)
        if (!path.exists()) return null
        val data = path.noLink().readBytes()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, data, 0, 12))
        cipher.updateAAD(name.toByteArray())
        return cipher.doFinal(data, 12, data.size - 12).decodeToString()
    }
    fun settings(): Settings {
        val original = read("settings")?.let { codec.decodeFromString<Settings>(it) } ?: return Settings()
        return original.copy(pairs = original.pairs.map { it.copy(alias = numericLabel(it.alias)) })
    }
    fun save(s: Settings) = write("settings", codec.encodeToString(s))
    fun jobs(): List<JobData> = home.listFiles().orEmpty().filter { it.name.matches(Regex("job-[a-f0-9]{32}.bin")) }
        .mapNotNull { job(it.nameWithoutExtension.removePrefix("job-")) }
    fun job(id: String): JobData? {
        require(idPattern.matches(id))
        return read("job-$id")?.let { codec.decodeFromString<JobData>(it) }?.let { it.copy(alias = numericLabel(it.alias)) }
    }
    fun save(j: JobData) = write("job-" + j.id, codec.encodeToString(j))
    fun ranges(id: String, bits: java.util.BitSet) = durable(File(home, "ack-$id"), bits.toByteArray())
    fun remove(j: JobData) {
        file("job-" + j.id).delete()
        File(home, "ack-" + j.id).delete()
    }
    fun receipts(): List<Receipt> = read("receipts")?.let { codec.decodeFromString(it) } ?: emptyList()
    fun history(): List<Past> = read("history")?.let { codec.decodeFromString<List<Past>>(it) }
        ?.map { it.copy(alias = numericLabel(it.alias)) } ?: emptyList()
    fun clear() = write("history", "[]")
    @Synchronized fun finish(j: JobData, names: List<String>) {
        if (!j.sending) {
            val receipt = Receipt(j.id, proof(j.secret, "receipt/" + j.id))
            write("receipts", codec.encodeToString((listOf(receipt) + receipts().filter { it.id != j.id }).take(256)))
        }
        if (!j.clip) {
            val past = Past(j.id, j.manifest.items.first().path, j.alias, j.manifest.bytes,
                j.sending, names, System.currentTimeMillis())
            write("history", codec.encodeToString((listOf(past) + history().filter { it.id != j.id }).take(100)))
        }
        remove(j)
    }
    override fun close() { lease.release(); lock.close() }
}

class Changed(val name: String) : IOException("Source changed • $name. Start a new transfer.")
class Space : IOException("Not enough space. Choose another folder or free space.")
class Declined(val reason: String) : IOException(reason)

fun unique(name: String, taken: (String) -> Boolean): String {
    if (!taken(name)) return name
    val dot = name.lastIndexOf('.').takeIf { it > 0 } ?: name.length
    for (n in 2..10000) {
        val next = name.take(dot) + " ($n)" + name.drop(dot)
        if (!taken(next)) return safePath(next)
    }
    error("Too many copies")
}
fun prepare(files: List<File>, kind: Content, progress: (Long, Long) -> Unit): Pair<Manifest, List<String>> {
    val inputs = mutableListOf<Pair<File, String>>()
    val used = mutableSetOf<String>()
    fun visit(f: File, path: String) {
        f.noLink()
        require(inputs.size < MAX_ITEMS)
        inputs += f to safePath(path)
        if (f.isDirectory) for (child in checkNotNull(f.listFiles()).sortedBy { it.name }) visit(child, "$path/" + child.name)
    }
    for (file in files) {
        val name = unique(safePath(file.name)) { normalize(it).lowercase() in used }
        used += normalize(name).lowercase()
        visit(file.absoluteFile, name)
    }
    val total = inputs.sumOf { if (it.first.isFile) it.first.length() else 0L }
    require(total in 0..MAX_CHUNKS * CHUNK.toLong())
    var done = 0L
    val entries = inputs.map { (f, path) ->
        if (f.isDirectory) Entry(path, directory = true)
        else {
            val size = f.length()
            val full = digest()
            val chunks = mutableListOf<String>()
            DataInputStream(f.inputStream()).use { input ->
                var left = size
                while (left > 0) {
                    val buf = ByteArray(minOf(CHUNK.toLong(), left).toInt())
                    input.readFully(buf)
                    full.update(buf)
                    chunks += buf.hash()
                    left -= buf.size
                    done += buf.size
                    progress(done, total)
                }
                if (input.read() != -1) throw Changed(path)
            }
            Entry(path, size, sha256 = full.digest().hex(), chunks = chunks)
        }
    }
    val m = Manifest(token(16), entries, kind).validate(::normalize)
    require(codec.encodeToString(m).toByteArray().size <= MAX_MANIFEST)
    return m to inputs.map { it.first.path }
}

fun readChunk(f: File, e: Entry, i: Int): ByteArray {
    if (!f.exists() || f.noLink().length() != e.size) throw Changed(e.path)
    val data = ByteArray(e.length(i))
    RandomAccessFile(f, "r").use { it.seek(i.toLong() * CHUNK); it.readFully(data) }
    if (data.hash() != e.chunks[i]) throw Changed(e.path)
    return data
}

fun verifySources(j: JobData, progress: (Long) -> Unit) {
    var done = 0L
    j.manifest.items.forEachIndexed { index, e ->
        val f = File(j.sources[index])
        if (!f.exists() || f.noLink().isDirectory != e.directory || (!e.directory && f.length() != e.size)) throw Changed(e.path)
        for (i in e.chunks.indices) { done += readChunk(f, e, i).size; progress(done) }
    }
}

fun JobData.roots() = manifest.items.filter { '/' !in it.path }
fun JobData.sourceRoots() = manifest.items.indices.filter { '/' !in manifest.items[it].path }.map { sources[it] }
fun JobData.stage(): File {
    require(idPattern.matches(stagingId))
    return File(destination,".tosslane-$stagingId")
}
fun JobData.targets() = roots().map { File(destination, names.getValue(it.path)).path }

class Sink(private val store: Store, var job: JobData, private val space: (File) -> Long = { it.usableSpace }) {
    val root = File(job.destination)
    val stage = job.stage()
    init {
        if (!root.isDirectory) check(root.mkdirs())
        root.noLink()
        stage.privateDir()
    }
    fun path(e: Entry): File {
        val head = e.path.substringBefore('/')
        val f = if (head in job.published) File(root, job.names.getValue(head) + e.path.removePrefix(head))
                else File(stage, e.path)
        require(f.absoluteFile == f.canonicalFile)
        return f
    }
    fun reconcile(tick: () -> Unit): Cursor {
        if (job.committing) recover()
        val valid = mutableSetOf<Int>()
        var n = 0
        job.manifest.items.forEach { e ->
            val f = path(e)
            if (!Files.exists(f.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                check(e.path.substringBefore('/') !in job.published)
                check(if (e.directory) f.mkdir() else f.createNewFile())
            }
            require(f.noLink().isDirectory == e.directory)
            if (!e.directory) {
                val published = e.path.substringBefore('/') in job.published
                RandomAccessFile(f, if (published) "r" else "rw").use { out ->
                    if (out.length() > e.size) { check(!published); out.setLength(e.size) }
                    for (i in e.chunks.indices) {
                        tick()
                        val size = e.length(i)
                        if (out.length() >= i.toLong() * CHUNK + size) {
                            val data = ByteArray(size)
                            out.seek(i.toLong() * CHUNK)
                            out.readFully(data)
                            if (data.hash() == e.chunks[i]) valid += n else check(!published)
                        }
                        n++
                    }
                }
            }
        }
        val cursor = Cursor(job.manifest, valid)
        if (space(root) < job.manifest.bytes - cursor.done) throw Space()
        return cursor
    }
    fun put(e: Entry, i: Int, data: ByteArray) {
        require(data.size == e.length(i) && data.hash() == e.chunks[i])
        require(e.path.substringBefore('/') !in job.published)
        RandomAccessFile(path(e).noLink(), "rw").use {
            it.seek(CHUNK.toLong() * i)
            it.write(data)
            it.fd.sync()
        }
    }
    private fun recover() {
        for ((name, target) in job.names) {
            if (name !in job.published && !File(stage, name).exists() && File(root, target).exists())
                job = job.copy(published = job.published + name)
        }
        store.save(job)
    }
    fun commit(tick: () -> Unit): List<String> {
        job.manifest.items.filterNot { it.directory }.forEach { e ->
            val sha = digest()
            val f = path(e).noLink()
            require(f.length() == e.size)
            f.inputStream().use { input ->
                val data = ByteArray(128 * 1024)
                while (true) {
                    tick()
                    val count = input.read(data)
                    if (count < 0) break
                    sha.update(data, 0, count)
                }
            }
            require(sha.digest().hex() == e.sha256) { "Verification failed" }
        }
        val contents = job.manifest.items.groupBy { it.path.substringBeforeLast('/',"") }
        for (dir in job.manifest.items.filter { it.directory && it.path.substringBefore('/') !in job.published }) {
            val expected = contents[dir.path].orEmpty().map { it.path.substringAfterLast('/') }.toSet()
            require(path(dir).noLink().list()?.toSet() == expected)
        }
        val used = job.names.values.map { normalize(it).lowercase() }.toMutableSet()
        for (entry in job.roots()) {
            val key = entry.path
            if (key in job.published) continue
            val target = unique(key) { name ->
                normalize(name).lowercase() in used || Files.exists(File(root, name).toPath(), LinkOption.NOFOLLOW_LINKS)
            }
            used += normalize(target).lowercase()
            job = job.copy(committing = true, names = job.names + (key to target))
            store.save(job)
            // No REPLACE_EXISTING. Directory and destination share a filesystem.
            Files.move(File(stage.noLink(), key).noLink().toPath(), File(root.noLink(), target).toPath())
            job = job.copy(published = job.published + key)
            store.save(job)
        }
        stage.delete()
        return job.targets()
    }
}

fun eraseTree(file: File) {
    if (Files.isSymbolicLink(file.toPath())) { file.delete(); return }
    if (file.isDirectory) file.noLink().listFiles()?.forEach(::eraseTree)
    file.delete()
}
