package lane

import android.content.*
import android.net.Uri
import android.os.Build.VERSION.SDK_INT
import android.os.Environment
import android.provider.MediaStore
import androidx.documentfile.provider.DocumentFile
import java.io.File
import java.security.MessageDigest

// The transfer job owns a private, verified staging copy until every provider write succeeds.
class Saves(val app: Context) {
    private val prefs = app.getSharedPreferences("save", 0)
    private val resolver = app.contentResolver
    private val legacy get() = File(app.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS), "TossLane")
    var tree: Uri?
        get() = prefs.getString("tree", null)?.let(Uri::parse)
        set(value) { prefs.edit().putString("tree", value?.toString()).apply() }
    fun pin(id: String) { check(prefs.edit().putString(id, tree?.toString().orEmpty()).commit()) }
    fun label(uri: Uri? = tree) = uri?.let { runCatching { DocumentFile.fromTreeUri(app, it)?.name }.getOrNull() ?: "Selected folder" }
        ?: if (SDK_INT >= 29) "Downloads/TossLane" else legacy.path

    private fun verifiedCopy(src: File, uri: Uri) {
        val digest = digest()
        checkNotNull(resolver.openOutputStream(uri, "w")).use { out ->
            src.inputStream().use { raw -> java.security.DigestInputStream(raw, digest).use { it.copyTo(out, 131072) } }
        }
        val read = digest()
        checkNotNull(resolver.openInputStream(uri)).use { input ->
            val bytes = ByteArray(131072)
            while (true) {
                val n = input.read(bytes)
                if (n < 0) break
                read.update(bytes,0,n)
            }
        }
        check(MessageDigest.isEqual(digest.digest(), read.digest()))
    }

    fun publish(id: String, files: List<File>): String {
        val uri = prefs.getString(id, "")!!.takeIf { it.isNotBlank() }?.let(Uri::parse)
        val root = uri?.let { checkNotNull(DocumentFile.fromTreeUri(app,it)) }
        fun export(src: File, parent: DocumentFile?, path: String) {
            if (parent != null) {
                val name = unique(src.name) { parent.findFile(it) != null }
                if (src.isDirectory) {
                    val folder = checkNotNull(parent.createDirectory(name))
                    checkNotNull(src.listFiles()).forEach { export(it, folder, "") }
                } else {
                    val temp = checkNotNull(parent.createFile("application/octet-stream", "incoming-" + token(8)))
                    try {
                        verifiedCopy(src, temp.uri)
                        if (!temp.renameTo(name)) {
                            val final = checkNotNull(parent.createFile("application/octet-stream", name))
                            try { verifiedCopy(src, final.uri) } catch (ex: Exception) { final.delete(); throw ex }
                            temp.delete()
                        }
                    } catch (ex: Exception) { temp.delete(); throw ex }
                }
            } else if (SDK_INT >= 29) {
                if (src.isDirectory) {
                    val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), path)
                    val folder = unique(src.name) { File(dir,it).exists() }
                    val sub = "$path$folder/"
                    val children = checkNotNull(src.listFiles())
                    if (children.isEmpty()) check(File(dir,folder).mkdirs())
                    children.forEach { export(it, null, sub) }
                } else {
                    val values = ContentValues().apply {
                        put(MediaStore.MediaColumns.DISPLAY_NAME, src.name)
                        put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/" + path)
                        put(MediaStore.MediaColumns.IS_PENDING, 1)
                    }
                    val entry = checkNotNull(resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values))
                    try {
                        verifiedCopy(src, entry)
                        values.clear()
                        values.put(MediaStore.MediaColumns.IS_PENDING, 0)
                        check(resolver.update(entry, values, null, null) == 1)
                    } catch (ex: Exception) { resolver.delete(entry,null,null); throw ex }
                }
            } else {
                legacy.mkdirs()
                val dest = File(legacy, unique(src.name) { File(legacy,it).exists() })
                val temp = File(legacy, ".partial-" + token(8))
                try {
                    check(src.copyRecursively(temp))
                    java.nio.file.Files.move(temp.toPath(), dest.toPath())
                } finally { if (temp.exists()) temp.deleteRecursively() }
            }
        }
        files.forEach { export(it, root, "TossLane/") }
        prefs.edit().remove(id).apply()
        return label(uri)
    }
}
