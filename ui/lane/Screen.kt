package lane

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.*
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import java.io.File
import kotlinx.coroutines.delay

private val ink = Color(0xff142f35)
private val teal = Color(0xff006757)
private val mint = Color(0xffd3f7e8)
private val muted = Color(0xff50696a)
private val paper = Color(0xfff5f8f6)
private val shape = RoundedCornerShape(22.dp)
private val scheme = lightColorScheme(primary = teal, onPrimary = Color.White, surface = Color.White,
    onSurface = ink, onBackground = ink, background = paper, primaryContainer = mint, onPrimaryContainer = ink)
private fun size(n: Long): String {
    var k = n.toDouble()
    var i = 0
    while (k >= 1024 && i < 4) { k /= 1024; i++ }
    return (if (i == 0) n.toString() else "%.1f".format(k)) + " " + listOf("B", "KB", "MB", "GB", "TB")[i]
}
@Composable private fun Label(s: String) = Text(s, fontSize = 14.sp, color = muted, lineHeight = 20.sp)
@Composable private fun Title(s: String) = Text(s, fontSize = 20.sp, fontWeight = FontWeight.SemiBold, color = ink)
@Composable private fun Block(color: Color = Color.White, content: @Composable ColumnScope.() -> Unit) =
    Column(Modifier.fillMaxWidth().clip(shape).background(color).padding(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp), content = content)
@Composable private fun Toggle(name: String, checked: Boolean, change: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(name, Modifier.weight(1f))
        Switch(checked, change)
    }
}
@Composable private fun Action(label: String, go: () -> Unit) {
    Button(go, Modifier.fillMaxWidth().heightIn(min = 52.dp)) { Text(label, fontSize = 16.sp, fontWeight = FontWeight.SemiBold) }
}
@Composable private fun Plane(modifier: Modifier) {
    Canvas(modifier) {
        val w = size.width
        val h = size.height
        fun fold(points: List<Pair<Float,Float>>, color: Color) {
            drawPath(Path().apply {
                moveTo(points.first().first * w, points.first().second * h)
                points.drop(1).forEach { lineTo(it.first * w, it.second * h) }
                close()
            }, color)
        }
        fold(listOf(.04f to .37f,.97f to .06f,.33f to .59f), Color(0xff88eec9))
        fold(listOf(.33f to .59f,.97f to .06f,.39f to .9f), Color(0xff3daf92))
        fold(listOf(.43f to .64f,.97f to .06f,.74f to .92f), Color.White)
    }
}
@Composable private fun Radar() {
    Box(Modifier.size(104.dp), Alignment.Center) {
        Canvas(Modifier.fillMaxSize()) {
            val r = size.width / 2
            listOf(.78f, .98f).forEach { drawCircle(teal.copy(alpha = .24f), it * r, style = Stroke(1.3.dp.toPx())) }
            drawCircle(teal, r * .58f)
            drawCircle(teal, r * .064f, center + Offset(-r * .76f, r * .18f))
            drawCircle(Color(0xffe48b43), r * .078f, center + Offset(r * .73f, -r * .65f))
        }
        Plane(Modifier.size(34.dp))
    }
}

@Composable
fun LaneScreen(host: Surface) {
    val e = host.engine
    val page by host.page.collectAsState()
    val prefs by e.settings.collectAsState()
    val selected by host.selection.collectAsState()
    val recipient by host.recipient.collectAsState()
    val peers by e.discovery.peers.collectAsState()
    val id by e.discovery.id.collectAsState()
    val status by e.status.collectAsState()
    val plainActive by e.plainActive.collectAsState()
    val incoming by e.incoming.collectAsState()
    val offer by e.offer.collectAsState()
    val pending by e.pending.collectAsState()
    val note by host.note.collectAsState()
    val ticket by host.ticket.collectAsState()
    val browser by e.browserCode.collectAsState()
    val consent by host.consent.collectAsState()
    var menu by remember { mutableStateOf(false) }
    var visibleMenu by remember { mutableStateOf(false) }
    var time by remember { mutableStateOf(now()) }
    LaunchedEffect(Unit) { while (true) { delay(1000); time = now() } }
    val visibility = prefs.visible(time)
    val temporary = prefs.until > time
    fun go(name: String) { host.page.value = name }
    MaterialTheme(colorScheme = scheme) {
        Box(Modifier.fillMaxSize().background(paper).safeDrawingPadding(), contentAlignment = Alignment.TopCenter) {
            Column(Modifier.widthIn(max = 640.dp).fillMaxWidth().verticalScroll(rememberScrollState()).padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.size(36.dp).background(teal, RoundedCornerShape(12.dp)), Alignment.Center) { Plane(Modifier.size(23.dp)) }
                    Spacer(Modifier.width(10.dp))
                    Text("TossLane", Modifier.weight(1f), fontSize = 23.sp, fontWeight = FontWeight.Bold, color = ink, letterSpacing = (-.7).sp)
                    if (page != "home") TextButton({ host.recipient.value = null; go("home") }) { Text("Done") }
                    else Box {
                        IconButton({ menu = true }) {
                            Canvas(Modifier.size(24.dp)) {
                                for (i in -1..1) drawCircle(ink, 2.dp.toPx(), center + Offset(i * 7.dp.toPx(), 0f))
                            }
                        }
                        DropdownMenu(menu, { menu = false }) {
                            listOf("History", "Trusted devices", "Advanced").forEach { label ->
                                DropdownMenuItem({ Text(label) }, { menu = false; go(label) })
                            }
                        }
                    }
                }
                if (note.isNotBlank()) Block(Color(0xffffedda)) {
                    Text(note)
                    TextButton({ host.note.value = "" }) { Text("Dismiss") }
                }
                if (page == "home") {
                    if (selected == null) {
                        Block(mint) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) {
                                    Label(if (visibility == Visibility.HIDDEN) "Hidden" else "Ready to receive")
                                    Text(aliasOf(id), fontSize = 26.sp, fontWeight = FontWeight.Bold, color = ink)
                                    Box {
                                        TextButton({ visibleMenu = true }, contentPadding = PaddingValues(0.dp)) {
                                            Text((if (temporary) "Sharing for " + ((prefs.until - time) / 60000 + 1) + " min"
                                            else when (visibility) {
                                                Visibility.EVERYONE -> "Everyone nearby"
                                                Visibility.HIDDEN -> "Hidden"
                                                Visibility.TRUSTED -> "Trusted devices only"
                                            }) + "  ▾")
                                        }
                                        DropdownMenu(visibleMenu, { visibleMenu = false }) {
                                            listOf("Everyone nearby", "Trusted devices only", "Hidden", "Share for 10 minutes").forEachIndexed { i, name ->
                                                DropdownMenuItem({ Text(name) }, {
                                                    e.configure { if (i == 3) it.copy(until = now() + 600000)
                                                        else it.copy(visibility = Visibility.entries[i], until = 0) }
                                                    visibleMenu = false
                                                })
                                            }
                                        }
                                    }
                                }
                                Radar()
                            }
                        }
                    } else Block(mint) {
                        Title("Send to a device")
                        Text(selected!!.description(), maxLines = 5)
                        if (host.touch) Label("Tap phones together or choose a recipient below.")
                        recipient?.let { peer -> Action("Send to " + peer.alias) { host.send(peer) } }
                        Row {
                            TextButton({ host.selection.value = null; host.recipient.value = null; host.password.value = ""; host.clear.value = false }) { Text("Remove") }
                            TextButton({ go("Advanced") }) { Text("Options") }
                        }
                    }
                    if (status.phase != Phase.IDLE && offer == null && incoming == null) Block {
                        Title(status.message)
                        if (status.total > 0) {
                            LinearProgressIndicator({ (status.done.toDouble() / status.total).toFloat() }, Modifier.fillMaxWidth())
                            Label(size(status.done) + " of " + size(status.total) +
                                (if (status.rate > 0) "  •  " + size(status.rate) + "/s" else "") +
                                (status.eta?.let { "  •  " + it + "s left" } ?: ""))
                        }
                        if (status.active) Row {
                            if (status.phase == Phase.TRANSFERRING && status.id.isNotEmpty()) TextButton({ e.pause() }) { Text("Pause") }
                            TextButton({ e.cancel() }) { Text("Cancel") }
                        } else TextButton({ e.status.value = Status() }) { Text("Dismiss") }
                    }
                    if (!status.active) pending.forEach { j ->
                        Block {
                            Title(if (j.clip) "Clipboard transfer" else j.manifest.items.first().path)
                            Label((if (j.sending) "To " else "From ") + j.alias + " • " + size(j.manifest.bytes))
                            Row {
                                TextButton({ e.resume(j.id, host.password.value) }) { Text("Resume") }
                                if (j.sending && !j.clip) TextButton({
                                    host.recipient.value = null
                                    host.select(Payload(j.sourceRoots().map(::File)))
                                    e.cancel(j.id)
                                }) { Text("Start over") }
                                TextButton({ e.cancel(j.id) }) { Text("Cancel") }
                            }
                        }
                    }
                    incoming?.let { p ->
                        Block {
                            Title("Shared clipboard")
                            Text(p.description(), maxLines = 5)
                            Row {
                                Button({ host.copy(p) }) { Text("Copy") }
                                TextButton({ host.save(p) }) { Text("Save") }
                                TextButton({ e.incoming.value = null }) { Text("Dismiss") }
                            }
                        }
                    }
                    if (selected == null && !status.active) Action("Send") { go("Send") }
                    Block {
                        Title("Nearby devices")
                        if (peers.isEmpty()) Label("Looking for devices… Keep TossLane open on both devices.")
                        peers.forEach { peer ->
                            Row(Modifier.fillMaxWidth().clickable(enabled = !status.active) {
                                if (selected == null) { host.recipient.value = peer; go("Send") } else host.send(peer)
                            }.padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                                Box(Modifier.size(42.dp).background(mint, CircleShape), Alignment.Center) {
                                    Text(peer.alias.take(1), fontWeight = FontWeight.Bold, color = teal)
                                }
                                Spacer(Modifier.width(12.dp))
                                Text(peer.alias, Modifier.weight(1f), fontWeight = FontWeight.Medium)
                                Text("›", fontSize = 25.sp, color = teal)
                            }
                        }
                        HorizontalDivider(color = Color(0xffe3ece8))
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                            TextButton({ host.showCode() }) { Text("Show QR") }
                            TextButton({ host.scan() }) { Text(host.scanLabel) }
                        }
                        if (!status.active) OutlinedButton({
                            if (host.password.value.isNotEmpty() || host.clear.value) {
                                host.note.value = "Browser pairing requires encrypted mode with transfer password off."
                            } else if (e.browser(selected) != null) {
                                host.selection.value = null
                                host.recipient.value = null
                            }
                        }, Modifier.fillMaxWidth()) { Text("Pair browser") }
                        if (host.canHost) OutlinedButton({ host.host() }, Modifier.fillMaxWidth()) { Text("Create a temporary network") }
                    }
                    Label((if (prefs.internet.enabled) "Internet assistance allowed  •  " else "Local only  •  ") + if (host.clear.collectAsState().value || plainActive) "File contents exposed" else "Encrypted transfers")
                } else {
                    Title(if (page == "Send" && recipient != null) "Send to " + recipient!!.alias else page)
                    when (page) {
                        "Send" -> Block {
                            Action("Choose files") { host.choose(false) }
                            OutlinedButton({ host.choose(true) }, Modifier.fillMaxWidth()) { Text("Choose folder") }
                            OutlinedButton({ host.readClipboard() }, Modifier.fillMaxWidth()) { Text("Preview clipboard") }
                        }
                        "History" -> {
                            val history by e.history.collectAsState()
                            if (history.isEmpty()) Label("Completed file transfers appear here.")
                            history.forEach { h ->
                                Block {
                                    Title(h.title)
                                    Label((if (h.sent) "Sent to " else "From ") + h.alias + " • " + size(h.bytes))
                                    if (h.sent) TextButton({ host.select(Payload(h.files.map(::File))) }) { Text("Send again") }
                                    else Text(h.files.joinToString("\n"))
                                }
                            }
                            if (history.isNotEmpty()) TextButton(e::clearHistory) { Text("Clear history") }
                        }
                        "Trusted devices" -> {
                            Toggle("Auto-accept trusted files", prefs.auto) { v -> e.configure { it.copy(auto = v) } }
                            prefs.pairs.forEach { pair ->
                                Block {
                                    Title(pair.alias)
                                    Toggle("Auto-accept files", pair.auto) { v ->
                                        e.configure { it.copy(pairs = it.pairs.map { p -> if (p == pair) p.copy(auto = v) else p }) }
                                    }
                                    TextButton({ e.configure { it.copy(pairs = it.pairs - pair) } }) { Text("Forget") }
                                }
                            }
                        }
                        "Advanced" -> Advanced(host, prefs)
                    }
                }
                Spacer(Modifier.height(12.dp))
            }
        }
        offer?.let { o -> key(o) { ApprovalDialog(host, o) } }
        consent?.let { (message, action) ->
            AlertDialog({ host.consent.value = null }, title = { Title("Temporary connection") },
                text = { Text(message) }, confirmButton = { Button({ host.consent.value = null; action() }) { Text("Continue") } },
                dismissButton = { TextButton({ host.consent.value = null }) { Text("Cancel") } })
        }
        browser?.let { code ->
            AlertDialog({ e.cancel() }, title = { Title("Pair browser • " + code.number) },
                text = { Column(Modifier.verticalScroll(rememberScrollState())) {
                    Label("Open TossLane in the browser and choose Scan code. Keep this one-time code private.")
                    val matrix = remember(code) { QRCodeWriter().encode(codec.encodeToString(BrowserCode.serializer(),code), BarcodeFormat.QR_CODE, 1, 1) }
                    Canvas(Modifier.fillMaxWidth().aspectRatio(1f).background(Color.White)) {
                        val u = size.width / matrix.width
                        for (y in 0 until matrix.height) for (x in 0 until matrix.width) if (matrix[x,y])
                            drawRect(Color.Black, Offset(x*u,y*u), Size(u+.3f,u+.3f))
                    }
                    Label("One transfer • " + ((code.expires - time) / 1000).coerceAtLeast(0) + "s")
                    if (code.ble.isNotBlank()) Label("Bluetooth available for small items up to 32 KB.")
                } }, confirmButton = { TextButton({ e.cancel() }) { Text("Cancel") } })
        }
        ticket?.let { t ->
            AlertDialog({ host.ticket.value = null }, title = { Title("Pair with " + aliasOf(t.id)) },
                text = { Column {
                    if (t.expires > time) {
                        val qr = remember(t) { QRCodeWriter().encode(t.encode(), BarcodeFormat.QR_CODE, 1, 1) }
                        Canvas(Modifier.fillMaxWidth().aspectRatio(1f).background(Color.White)) {
                            val u = size.width / qr.width
                            for (y in 0 until qr.height) for (x in 0 until qr.width) if (qr[x,y])
                                drawRect(Color.Black, Offset(x*u,y*u), Size(u+.3f,u+.3f))
                        }
                        Label("Scan on the sending device. Single use • " + (t.expires - time) / 1000 + "s")
                    } else Label("Code expired. Close and show another code.")
                } }, confirmButton = { TextButton({ host.ticket.value = null }) { Text("Close") } })
        }
    }
}

@Composable private fun ApprovalDialog(host: Surface, o: Offer) {
    var rememberPair by remember { mutableStateOf(o.remember) }
    var password by remember { mutableStateOf("") }
    var plain by remember { mutableStateOf(false) }
    fun deny() { o.reply.complete(Approval(false)) }
    AlertDialog(::deny, title = { Title(if (o.password) "Protected transfer" else "From " + o.alias) }, text = {
        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (o.password) {
                Text(o.alias)
                OutlinedTextField(password, { password = it }, label = { Text("Password") }, visualTransformation = PasswordVisualTransformation())
            } else {
                Label(if (o.trusted) "Trusted device" else if (o.authenticated) "Paired for this session" else "New device • Confirm who is sending")
                Text(o.manifest.items.size.toString() + (if (o.manifest.items.size == 1) " item • " else " items • ") + size(o.manifest.bytes))
                Text(o.manifest.items.joinToString("\n") { it.path })
                if (o.manifest.kind == Content.FILES) {
                    Label("Save to " + host.destination)
                    TextButton(host::chooseDestination) { Text("Change folder") }
                } else Label("Private inbox • Copy or save after receiving")
                if (!o.trusted && !o.browser) Toggle("Remember device", rememberPair) { rememberPair = it }
                if (o.plain) Toggle("Expose file contents on this network", plain) { plain = it }
            }
        }
    }, confirmButton = {
        Button({ o.reply.complete(Approval(true, rememberPair, host.engine.folder, password, plain)) },
            enabled = (!o.plain || plain) && (!o.password || password.isNotBlank())) { Text(if (o.password) "Continue" else "Accept") }
    }, dismissButton = { TextButton(::deny) { Text("Decline") } })
}

@Composable private fun Advanced(h: Surface, s: Settings) {
    val e = h.engine
    val pass by h.password.collectAsState()
    val plain by h.clear.collectAsState()
    Block {
        Title("Receiving")
        Label(h.destination)
        TextButton(h::chooseDestination) { Text("Change folder") }
        if (h.touch) {
            Toggle("Stay available in background", s.background) { v -> e.configure { it.copy(background = v) } }
            TextButton(h::qrImage) { Text("Read a QR image") }
            TextButton(h::radios) { Text("Allow nearby connections") }
        } else Toggle("Launch at login", s.login) { h.login(it) }
    }
    Block {
        Title("Protection")
        OutlinedTextField(pass, { h.password.value = it.take(512); h.clear.value = false }, label = { Text("Password for next transfer") },
            visualTransformation = PasswordVisualTransformation(), singleLine = true)
        Toggle("Allow unencrypted local files", s.allowClear) { v ->
            h.clear.value = false
            e.configure { it.copy(allowClear = v) }
        }
        if (s.allowClear && pass.isEmpty()) {
            Label("Anyone on this link may be able to read file contents. Both sides must agree.")
            Toggle("Send next file without encryption", plain) { h.clear.value = it }
        }
    }
    Block {
        Title("Internet assistance")
        var policy by remember { mutableStateOf(s.internet) }
        Toggle("Allow WebRTC", policy.enabled) { policy = policy.copy(enabled = it) }
        if (policy.enabled) {
            Label("Use an existing local connection to exchange candidates. Your server can see your public address.")
            OutlinedTextField(policy.stun, { policy = policy.copy(stun = it.trim()) }, label = { Text("STUN server (optional)") }, singleLine = true)
            Toggle("Allow mobile or metered data",policy.metered) { policy = policy.copy(metered = it) }
            Toggle("Allow TURN relay",policy.allowRelay) { policy = policy.copy(allowRelay = it) }
            if (policy.allowRelay) {
                OutlinedTextField(policy.turn, { policy = policy.copy(turn = it.trim()) }, label = { Text("TURN server") }, singleLine = true)
                OutlinedTextField(policy.username, { policy = policy.copy(username = it) }, label = { Text("Relay user") }, singleLine = true)
                OutlinedTextField(policy.credential, { policy = policy.copy(credential = it) }, label = { Text("Relay credential") },
                    singleLine = true, visualTransformation = PasswordVisualTransformation())
            }
        }
        if (policy != s.internet) Button({
            if (!policy.enabled || (policy.valid(false) && (!policy.allowRelay || policy.valid(true))))
                e.configure { it.copy(internet = policy, preferred = null) }
            else h.note.value = "Check your STUN or TURN address and relay credentials."
        }) { Text("Save internet settings") }
        if (s.internet.enabled) {
            Toggle("Prefer direct WebRTC", s.preferred == Link.ICE) { v -> e.configure { it.copy(preferred = if (v) Link.ICE else null) } }
            if (s.internet.allowRelay) Toggle("Force relay for WebRTC", s.preferred == Link.RELAY) { v ->
                e.configure { it.copy(preferred = if (v) Link.RELAY else null) }
            }
        }
    }
    Block {
        Title("Connections")
        val links = if (h.touch) listOf(Link.IP, Link.RFCOMM, Link.BLE, Link.NFC, Link.HOTSPOT, Link.DIRECT) else listOf(Link.IP, Link.BLE, Link.RFCOMM)
        for (l in links) {
            val label = when (l) {
                Link.NFC -> "NFC only • experimental, 4 KB"
                Link.IP -> "Local network"
                else -> l.name
            }
            Toggle(label, l in s.enabled) { v -> e.configure { it.copy(enabled = if (v) it.enabled + l else it.enabled - l) } }
            if (l in s.enabled && links.size > 1) TextButton({
                e.configure { it.copy(preferred = if (s.preferred == l) null else l) }
            }) { Text(if (s.preferred == l) "Preferred • tap for automatic" else "Prefer " + l.name) }
        }
        val status by e.status.collectAsState()
        val nearby by e.discovery.peers.collectAsState()
        Label((if (s.internet.enabled) "Internet allowed • " else "Local only • ") + (status.link?.name ?: "No active route") + " • " + nearby.size + " nearby")
    }
}
