@file:Suppress("DEPRECATION")
package lane

import android.Manifest.permission.*
import android.app.*
import android.content.*
import android.content.pm.PackageManager
import android.net.Uri
import android.net.wifi.WifiManager
import android.nfc.NfcAdapter
import android.os.Build.VERSION.SDK_INT
import android.os.Bundle
import android.provider.OpenableColumns
import android.security.keystore.*
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts.*
import androidx.core.content.FileProvider
import androidx.documentfile.provider.DocumentFile
import com.journeyapps.barcodescanner.*
import java.io.File
import java.security.KeyStore
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

object AndroidKey : KeyProvider {
    override fun key(home: File): SecretKey {
        val keys = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (keys.getKey("lane", null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance("AES", "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder("lane", KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
        }.generateKey()
    }
}

class PhoneApp : Application() {
    val phone by lazy {
        val home = File(filesDir, "lane").canonicalFile
        Phone(this, Engine(Store(home, AndroidKey), File(home, "verified"), discover = true))
    }
}

class MainActivity : ComponentActivity() {
    val phone get() = (application as PhoneApp).phone
    val files = registerForActivityResult(OpenMultipleDocuments()) { if (it.isNotEmpty()) phone.stage(it) }
    val folder = registerForActivityResult(OpenDocumentTree()) { it?.let { tree -> phone.stage(listOf(tree), tree = true) } }
    val destination = registerForActivityResult(OpenDocumentTree()) { uri ->
        if (uri != null) phone.attempt("This folder cannot be used. Choose another.") {
            contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            phone.saves.tree = uri
            phone.note.value = "Save folder changed"
        }
    }
    val qrImage = registerForActivityResult(OpenDocument()) { uri ->
        if (uri != null) phone.attempt("Could not read the pairing code. Ask for a new image.") {
            val options = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
            contentResolver.openInputStream(uri)?.use { android.graphics.BitmapFactory.decodeStream(it,null,options) }
            require(options.outWidth.toLong()*options.outHeight in 1L..16000000L)
            while (maxOf(options.outWidth,options.outHeight)/options.inSampleSize.coerceAtLeast(1) > 1600)
                options.inSampleSize = options.inSampleSize.coerceAtLeast(1) * 2
            options.inJustDecodeBounds = false
            val image = checkNotNull(contentResolver.openInputStream(uri)?.use { android.graphics.BitmapFactory.decodeStream(it,null,options) })
            val pixels = IntArray(image.width * image.height)
            image.getPixels(pixels,0,image.width,0,0,image.width,image.height)
            val source = com.google.zxing.RGBLuminanceSource(image.width,image.height,pixels)
            val bitmap = com.google.zxing.BinaryBitmap(com.google.zxing.common.HybridBinarizer(source))
            phone.picked(decodeTicket(com.google.zxing.qrcode.QRCodeReader().decode(bitmap).text))
        }
    }
    val scanner = registerForActivityResult(ScanContract()) { r -> r.contents?.let { text ->
        phone.attempt("Invalid or expired code. Show a new QR code.") { phone.picked(decodeTicket(text)) }
    } }
    val permissions = registerForActivityResult(RequestMultiplePermissions()) { result ->
        if (result.values.any { !it }) phone.note.value = "Some connections are unavailable. Review Nearby devices in Settings or use another connection."
        phone.links.restart()
    }
    private var ui: Job? = null
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        phone.activity = this
        if (savedInstanceState == null) phone.share(intent)
        setContent { LaneScreen(phone) }
        if (!getPreferences(0).getBoolean("asked", false)) {
            getPreferences(0).edit().putBoolean("asked", true).apply()
            phone.radios()
        }
    }
    override fun onNewIntent(intent: Intent) { super.onNewIntent(intent); phone.share(intent) }
    override fun onResume() {
        super.onResume()
        phone.activity = this
        phone.foreground.value = true
        phone.links.restart()
        ui = phone.engine.scope.launch(Dispatchers.Main) {
            phone.selection.collect { p ->
                val nfc = NfcAdapter.getDefaultAdapter(this@MainActivity) ?: return@collect
                if (p == null) nfc.disableReaderMode(this@MainActivity)
                else nfc.enableReaderMode(this@MainActivity, { tag -> readTap(phone, tag) },
                    NfcAdapter.FLAG_READER_NFC_A or NfcAdapter.FLAG_READER_SKIP_NDEF_CHECK, null)
            }
        }
    }
    override fun onPause() {
        ui?.cancel()
        NfcAdapter.getDefaultAdapter(this)?.disableReaderMode(this)
        super.onPause()
    }
    override fun onStop() { phone.foreground.value = false; super.onStop() }
    override fun onDestroy() { if (phone.activity === this) phone.activity = null; super.onDestroy() }
}

class Phone(val app: PhoneApp, engine: Engine) : Surface(engine) {
    var activity: MainActivity? = null
    override val touch = true
    override val scanLabel = "Scan QR"
    override val canHost = true
    val foreground = MutableStateFlow(false)
    val saves = Saves(app)
    override val destination get() = saves.label()
    val links = Links(this)
    private val clipboard get() = app.getSystemService(ClipboardManager::class.java)
    init {
        engine.onAccepted = { if (!it.clip) saves.pin(it.id) }
        engine.onCommit = { j, files -> saves.publish(j.id, files.map(::File)) }
        engine.onPublished = { files ->
            files.map(::File).filter { it.parentFile == engine.defaultFolder }.forEach(::eraseTree)
        }
        engine.dial = links::dial
        engine.ice = PhoneIce(app)
        engine.webBluetooth = { BrowserGatt(this,it).start() }
        engine.scope.launch {
            engine.status.map { it.id.takeIf { id -> it.phase == Phase.PAUSED && idPattern.matches(id) } }
                .distinctUntilChanged().collect { app.pausedNotification(it) }
        }
        val lock = app.getSystemService(WifiManager::class.java)?.createMulticastLock("TossLane")
        engine.scope.launch {
            combine(foreground, engine.status, engine.settings) { front, status, prefs ->
                Triple(front, status.active, prefs.background)
            }.distinctUntilChanged().collect { (front, active, background) ->
                engine.open = front || active || background
                if (engine.open && lock?.isHeld == false) runCatching { lock.acquire() }
                if (!engine.open && lock?.isHeld == true) lock.release()
                if (active || background) runCatching { app.startForegroundService(Intent(app, ActiveTransfer::class.java)) }
                else app.stopService(Intent(app, ActiveTransfer::class.java))
                if (!engine.open) links.stop()
            }
        }
        engine.scope.launch {
            engine.status.collect {
                if (it.phase in listOf(Phase.COMPLETE, Phase.CANCELLED, Phase.FAILED)) {
                    ticket.value = null
                    links.leave()
                }
            }
        }
    }
    override fun radios() {
        val list = buildList {
            if (SDK_INT >= 37) add(ACCESS_LOCAL_NETWORK)
            if (SDK_INT >= 33) { add(POST_NOTIFICATIONS); add(NEARBY_WIFI_DEVICES) }
            else { add(ACCESS_COARSE_LOCATION); add(ACCESS_FINE_LOCATION) }
            if (SDK_INT >= 31) { add(BLUETOOTH_SCAN); add(BLUETOOTH_ADVERTISE); add(BLUETOOTH_CONNECT) }
        }.filter { app.checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (list.isNotEmpty()) activity?.permissions?.launch(list.toTypedArray()) else links.restart()
    }
    override fun choose(directory: Boolean) {
        if (directory) activity?.folder?.launch(null) else activity?.files?.launch(arrayOf("*/*"))
    }
    override fun chooseDestination() { activity?.destination?.launch(null) }
    override fun qrImage() { activity?.qrImage?.launch(arrayOf("image/*")) }
    override fun scan() { activity?.scanner?.launch(ScanOptions().setDesiredBarcodeFormats(ScanOptions.QR_CODE)
        .setBeepEnabled(false).setOrientationLocked(false).setPrompt("Scan the other device’s TossLane code")) }
    override fun showCode() { ticket.value = links.ticket() }
    override fun host() {
        consent.value = "Create a private Wi-Fi network for this transfer? This may disconnect your current Wi-Fi. Scan the new code on the other device." to { links.host() }
    }
    override fun picked(t: Ticket) {
        if (selection.value == null && t.wifi.isEmpty()) { note.value = "Select something to send first, then scan again."; page.value = "Send"; return }
        if (t.wifi.isNotEmpty()) consent.value = "Temporarily join the other device’s Wi-Fi? This may interrupt your current connection." to { links.join(t) }
        else links.handoff(t)
    }
    fun share(intent: Intent?) {
        if (intent?.action !in listOf(Intent.ACTION_SEND, Intent.ACTION_SEND_MULTIPLE)) return
        intent ?: return
        recipient.value = null
        attempt("This selection cannot be read. Choose the files in TossLane.") {
            val streams = if (intent.action == Intent.ACTION_SEND_MULTIPLE)
                intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM).orEmpty()
            else listOfNotNull(intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM))
            if (streams.isNotEmpty()) stage(streams)
            else intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.let {
                select(clipText(spool(), it.toString(), false))
            }
        }
    }
    fun stage(uris: List<Uri>, kind: Content = Content.FILES, tree: Boolean = false) {
        engine.scope.launch {
            attempt("Could not read the selection. Check permissions and free space, then select it again.") {
                note.value = "Preparing selection…"
                val dir = spool()
                var count = 0
                fun snapshot(document: DocumentFile, parent: File, depth: Int): File {
                    require(++count <= MAX_ITEMS && depth <= 64)
                    val name = safePath(document.name ?: "Shared file").also { require('/' !in it) }
                    val target = File(parent, unique(name) { File(parent, it).exists() })
                    if (document.isDirectory) {
                        check(target.mkdir())
                        document.listFiles().forEach { snapshot(it, target, depth+1) }
                    } else {
                        checkNotNull(app.contentResolver.openInputStream(document.uri)).use { input ->
                            target.outputStream().use { out -> input.copyTo(out, 131072); out.fd.sync() }
                        }
                    }
                    return target
                }
                val files = uris.map { uri ->
                    require(uri.scheme == "content" && uri.authority != "app.tosslane.inbox")
                    val doc = if (tree) DocumentFile.fromTreeUri(app, uri) else DocumentFile.fromSingleUri(app, uri)
                    snapshot(checkNotNull(doc), dir, 0)
                }
                select(Payload(files, kind))
            }
        }
    }
    override fun readClipboard() = attempt("Copy text, an image or files first.") {
        val c = checkNotNull(clipboard.primaryClip)
        val items = (0 until c.itemCount).map { c.getItemAt(it) }
        val uris = items.mapNotNull { it.uri }
        val first = items.first()
        when {
            uris.isNotEmpty() -> stage(uris, if (uris.size == 1 && c.description.hasMimeType("image/*")) Content.IMAGE else Content.REFERENCES)
            first.htmlText != null -> select(clipText(spool(), first.htmlText!!, true))
            else -> select(clipText(spool(), checkNotNull(first.text).toString(), false))
        }
    }
    override fun copy(payload: Payload) = attempt("Could not copy. Use Save instead.") {
        val c = when (payload.kind) {
            Content.TEXT -> ClipData.newPlainText("TossLane", payload.files.single().readText())
            Content.HTML -> cleanHtml(payload.files.single().readText()).let { ClipData.newHtmlText("TossLane", plainText(it), it) }
            else -> {
                val uris = payload.files.flatMap { it.walkTopDown().filter(File::isFile).toList() }
                    .map { FileProvider.getUriForFile(app, "app.tosslane.inbox", it) }
                ClipData.newUri(app.contentResolver, "TossLane", uris.first()).apply {
                    uris.drop(1).forEach { addItem(ClipData.Item(it)) }
                }
            }
        }
        clipboard.setPrimaryClip(c)
        engine.incoming.value = null
        note.value = "Copied to clipboard"
    }
    override fun save(payload: Payload) {
        engine.scope.launch {
            attempt("Save failed. Select a different folder in Advanced.") {
                val id = token(16)
                saves.pin(id)
                note.value = "Saved to " + saves.publish(id, payload.files)
                engine.incoming.value = null
            }
        }
    }
}
