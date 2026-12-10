package lane

import androidx.compose.runtime.*
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.*
import com.google.zxing.*
import com.google.zxing.common.HybridBinarizer
import java.awt.*
import java.awt.datatransfer.*
import java.awt.dnd.*
import java.awt.event.*
import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO
import javax.swing.JFileChooser
import javax.swing.SwingUtilities
import kotlinx.coroutines.launch

private val windows = System.getProperty("os.name").startsWith("Windows")
internal class DesktopHost(e: Engine, private val testClipboard: Clipboard? = null) : Surface(e) {
    lateinit var owner: Window
    private fun chooser(dir: Boolean, multi: Boolean = false, selected: (List<File>) -> Unit) {
        SwingUtilities.invokeLater {
            val fc = JFileChooser().apply {
                isMultiSelectionEnabled = multi
                if (dir) fileSelectionMode = JFileChooser.DIRECTORIES_ONLY
            }
            if (fc.showOpenDialog(owner) == JFileChooser.APPROVE_OPTION)
                selected(if (multi) fc.selectedFiles.toList() else listOf(fc.selectedFile))
        }
    }
    override fun choose(directory: Boolean) = chooser(directory, !directory) { select(Payload(it)) }
    override fun chooseDestination() = chooser(true) { files ->
        engine.configure { it.copy(destination = files.first().canonicalPath) }
    }
    override fun scan() = chooser(false) { files ->
        attempt("Could not read that code. Select a fresh TossLane QR image.") {
            val img = ImageIO.read(files.first())
            val buffer = img.getRGB(0,0,img.width,img.height,null,0,img.width)
            val source = RGBLuminanceSource(img.width,img.height,buffer)
            val t = decodeTicket(MultiFormatReader().decode(BinaryBitmap(HybridBinarizer(source))).text)
            picked(t)
        }
    }
    override fun picked(t: Ticket) {
        if (t.wifi.isEmpty()) {
            if (selection.value == null) { note.value = "Select files first, then scan the recipient’s code."; page.value = "Send"; return }
            return super.picked(t)
        }
        consent.value = "Join the temporary Wi-Fi network? Your current connection may be interrupted." to {
            engine.scope.launch {
                attempt("Could not join. Use your system Wi-Fi settings and try again.") {
                    TemporaryWifi.join(t, engine)
                    send(t.peer().copy(routes = addresses().filterIsInstance<java.net.Inet4Address>().flatMap { local ->
                        t.peer().routes.map { it.copy(bind = local.hostAddress) }
                    }))
                }
            }
        }
    }
    override val canHost = true
    override val canJoin = true
    override fun host() {
        consent.value = "Creating a temporary network may interrupt your Wi-Fi. Scan its code on the other device to join." to {
            engine.scope.launch {
                attempt("Cannot create a temporary network. Check Wi-Fi permissions or create one on the other device.") {
                    ticket.value = TemporaryWifi.host(engine)
                }
            }
        }
    }
    private val clipboard get() = testClipboard ?: Toolkit.getDefaultToolkit().systemClipboard
    override fun readClipboard() = attempt("No supported clipboard content. Copy text, an image or files first.") {
        val contents = checkNotNull(clipboard.getContents(null))
        val html = contents.transferDataFlavors.firstOrNull { it.isMimeTypeEqual("text/html") }
        val dir = spool()
        val payload = when {
            contents.isDataFlavorSupported(DataFlavor.javaFileListFlavor) -> {
                val files = (contents.getTransferData(DataFlavor.javaFileListFlavor) as List<*>).filterIsInstance<File>()
                require(files.isNotEmpty())
                Payload(files, Content.REFERENCES)
            }
            contents.isDataFlavorSupported(DataFlavor.imageFlavor) -> {
                val source = contents.getTransferData(DataFlavor.imageFlavor) as Image
                require(source.getWidth(null).toLong() * source.getHeight(null) in 1..32000000L)
                val img = BufferedImage(source.getWidth(null), source.getHeight(null), BufferedImage.TYPE_INT_ARGB)
                img.createGraphics().apply { drawImage(source,0,0,null); dispose() }
                val file = File(dir, "Clipboard.png")
                ImageIO.write(img,"png",file)
                Payload(listOf(file), Content.IMAGE, "Image • " + img.width + " × " + img.height)
            }
            html != null -> clipText(dir, html.getReaderForText(contents).use { it.readText() }, true)
            else -> clipText(dir, contents.getTransferData(DataFlavor.stringFlavor) as String, false)
        }
        select(payload)
    }
    override fun copy(payload: Payload) = attempt("Copy failed. Save the content instead.") {
        val data = linkedMapOf<DataFlavor, Any>()
        val file = payload.files.first()
        when (payload.kind) {
            Content.TEXT -> data[DataFlavor.stringFlavor] = file.readText()
            Content.HTML -> {
                val clean = cleanHtml(file.readText())
                data[DataFlavor.fragmentHtmlFlavor] = clean
                data[DataFlavor.stringFlavor] = plainText(clean)
            }
            Content.IMAGE -> ImageIO.createImageInputStream(file).use { input ->
                val reader = ImageIO.getImageReaders(input).next()
                try {
                    reader.input = input
                    require(reader.getWidth(0).toLong() * reader.getHeight(0) in 1..32000000L)
                    data[DataFlavor.imageFlavor] = reader.read(0)
                } finally { reader.dispose() }
            }
            else -> data[DataFlavor.javaFileListFlavor] = payload.files
        }
        clipboard.setContents(object : Transferable {
            override fun getTransferDataFlavors() = data.keys.toTypedArray()
            override fun isDataFlavorSupported(flavor: DataFlavor) = flavor in data
            override fun getTransferData(flavor: DataFlavor) = data[flavor] ?: throw UnsupportedFlavorException(flavor)
        }, null)
        engine.incoming.value = null
        note.value = "Copied to clipboard"
    }
    override fun login(enable: Boolean) = attempt("Could not change login preferences. Check your desktop settings.") {
        val launcher = System.getProperty("tosslane.launcher") ?: File("tools/tosslane").canonicalPath
        if (windows) {
            val cmd = mutableListOf("reg.exe", if (enable) "add" else "delete",
                "HKCU\\Software\\Microsoft\\Windows\\CurrentVersion\\Run", "/v", "TossLane", "/f")
            if (enable) cmd += listOf("/t","REG_SZ","/d","\"$launcher\"")
            check(ProcessBuilder(cmd).start().waitFor() == 0)
        } else {
            val file = File(System.getProperty("user.home"), ".config/autostart/tosslane.desktop")
            if (enable) {
                require(!launcher.contains('\n') && !launcher.contains('"'))
                file.parentFile!!.mkdirs()
                file.writeText("[Desktop Entry]\nName=TossLane\nType=Application\nExec=\"$launcher\"\n")
            } else file.delete()
        }
        engine.configure { it.copy(login = enable) }
    }
}

fun desktop(e: Engine, files: List<File>) = application {
    val host = remember { DesktopHost(e).also { if (files.isNotEmpty()) it.select(Payload(files)) } }
    var shown by remember { mutableStateOf(true) }
    var tray by remember { mutableStateOf(false) }
    fun quit() { Radio.stop(); TemporaryWifi.close(); e.close(); exitApplication() }
    Window(onCloseRequest = { if (tray) shown = false else quit() }, visible = shown, title = "TossLane",
        state = rememberWindowState(width = 540.dp, height = 744.dp)) {
        DisposableEffect(window) {
            host.owner = window
            val server = Launch.listen(e) { paths ->
                SwingUtilities.invokeLater {
                    shown = true
                    window.toFront()
                    if (paths.isNotEmpty()) host.select(Payload(paths))
                }
            }
            window.minimumSize = java.awt.Dimension(370, 480)
            val drop = DropTarget(window, object : DropTargetAdapter() {
                override fun drop(event: DropTargetDropEvent) {
                    if (!event.isDataFlavorSupported(DataFlavor.javaFileListFlavor)) { event.rejectDrop(); return }
                    event.acceptDrop(DnDConstants.ACTION_COPY)
                    val list = (event.transferable.getTransferData(DataFlavor.javaFileListFlavor) as List<*>).filterIsInstance<File>()
                    if (list.isNotEmpty()) host.select(Payload(list))
                    event.dropComplete(list.isNotEmpty())
                }
            })
            val listener = KeyEventDispatcher { key ->
                if (window.isActive && key.id == KeyEvent.KEY_PRESSED && key.isControlDown) {
                    when (key.keyCode) {
                        KeyEvent.VK_O -> host.choose(false)
                        KeyEvent.VK_H -> host.page.value = "History"
                        KeyEvent.VK_V -> if (host.page.value == "home" && e.offer.value == null) host.readClipboard() else return@KeyEventDispatcher false
                        else -> return@KeyEventDispatcher false
                    }
                    true
                } else false
            }
            val keys = KeyboardFocusManager.getCurrentKeyboardFocusManager()
            keys.addKeyEventDispatcher(listener)
            val icon = BufferedImage(64,64,BufferedImage.TYPE_INT_ARGB)
            icon.createGraphics().apply {
                color = Color(0,103,87); fillRoundRect(0,0,64,64,18,18)
                color = Color.WHITE; fillPolygon(intArrayOf(6,56,42,29,56,21), intArrayOf(24,9,54,38,9,33),6)
                dispose()
            }
            window.iconImage = icon
            val item = if (SystemTray.isSupported()) runCatching {
                val menu = PopupMenu()
                fun button(label: String, action: () -> Unit) { menu.add(MenuItem(label).apply { addActionListener { action() } }) }
                button("Open TossLane") { shown = true; window.toFront() }
                button("Send files…") { shown = true; host.choose(false) }
                button("Hide from nearby devices") { e.configure { it.copy(visibility = Visibility.HIDDEN, until = 0) } }
                button("Quit") { quit() }
                TrayIcon(icon,"TossLane",menu).apply {
                    isImageAutoSize = true
                    addActionListener { shown = true; window.toFront() }
                    SystemTray.getSystemTray().add(this)
                    tray = true
                }
            }.getOrNull() else null
            onDispose {
                server.close()
                if (item != null) SystemTray.getSystemTray().remove(item)
                keys.removeKeyEventDispatcher(listener)
                drop.isActive = false
            }
        }
        LaneScreen(host)
    }
}
