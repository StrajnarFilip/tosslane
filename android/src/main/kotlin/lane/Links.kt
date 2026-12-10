@file:Suppress("MissingPermission", "DEPRECATION")
package lane

import android.bluetooth.*
import android.bluetooth.le.*
import android.content.*
import android.net.*
import android.net.wifi.*
import android.net.wifi.p2p.*
import android.os.*
import android.os.Build.VERSION.SDK_INT
import java.io.*
import java.net.*
import java.util.UUID
import kotlinx.coroutines.*

private val service = UUID.fromString("544f5353-4c41-4e45-8001-17435b714002")
private class RadioPipe(val socket: BluetoothSocket, override val link: Link, scope: CoroutineScope) : Pipe {
    // BluetoothSocket has no SO_TIMEOUT. Bound stalls without limiting the
    // duration of a slow, continuously progressing transfer.
    @Volatile private var last = SystemClock.elapsedRealtime()
    @Volatile private var limit = 10000
    private fun progress() { last = SystemClock.elapsedRealtime() }
    private val watchdog = scope.launch {
        while (isActive) {
            delay(1000)
            if (SystemClock.elapsedRealtime() - last > limit) {
                runCatching { socket.close() }
                break
            }
        }
    }
    override val input = object : FilterInputStream(socket.inputStream) {
        override fun read() = super.read().also { progress() }
        override fun read(b: ByteArray, off: Int, len: Int) = super.read(b,off,len).also { progress() }
    }
    override val output = object : OutputStream() {
        private val stream = socket.outputStream
        override fun write(b: Int) { stream.write(b); progress() }
        override fun write(b: ByteArray, off: Int, len: Int) { stream.write(b,off,len); progress() }
        override fun flush() = stream.flush()
    }
    override fun timeout(ms: Int) { progress(); limit = ms }
    override fun close() { watchdog.cancel(); socket.close() }
}
private fun bluetoothId(s: String) = UUID.fromString(
    s.take(8) + "-" + s.substring(8,12) + "-" + s.substring(12,16) + "-" + s.substring(16,20) + "-" + s.drop(20))

class Links(val host: Phone) {
    val app = host.app
    val e = host.engine
    private val cm = app.getSystemService(ConnectivityManager::class.java)
    private val wifi = app.getSystemService(WifiManager::class.java)
    private val bt get() = app.getSystemService(BluetoothManager::class.java)?.adapter
    private val handler = Handler(Looper.getMainLooper())
    private val retire = Runnable {
        if (!e.status.value.active) leave()
    }
    private var hot: WifiManager.LocalOnlyHotspotReservation? = null
    private var p2p: Pair<WifiP2pManager, WifiP2pManager.Channel>? = null
    private var ssid = ""
    private var pass = ""
    private var joining: ConnectivityManager.NetworkCallback? = null
    @Volatile private var network: Network? = null
    private var radio: Job? = null
    private var classic: BluetoothServerSocket? = null
    private var ble: BluetoothServerSocket? = null
    private val aware = if (SDK_INT >= 29) Aware(host) else null
    @Volatile var tap: Pipe? = null
    private val scan = object : ScanCallback() {
        override fun onScanResult(type: Int, result: android.bluetooth.le.ScanResult) {
            val address = runCatching { result.device.address }.getOrNull() ?: return
            result.scanRecord?.serviceUuids?.forEach { uuid ->
                val hex = uuid.toString().replace("-", "")
                if (!hex.startsWith("544f5353")) return@forEach
                val id = hex.take(28) + "0000"
                val psm = hex.takeLast(4).toInt(16)
                if (psm > 0 && SDK_INT >= 29) e.discovery.found(id,Candidate(address,psm,Link.BLE))
                e.discovery.found(id,Candidate(address,1,Link.RFCOMM))
            }
        }
    }
    private val advertise = object : AdvertiseCallback() {}
    private fun serve(s: BluetoothServerSocket, link: Link) = e.scope.launch {
        try { while (isActive) e.accept(RadioPipe(s.accept(),link,e.scope)) } catch (_: IOException) {}
    }
    @Synchronized fun restart() {
        if (radio?.isActive == true) return
        radio = e.scope.launch {
            var tag = ""
            var scanning = false
            while (isActive) {
                val prefs = e.settings.value
                val visible = e.open && prefs.visible(now()) != Visibility.HIDDEN
                if (visible && Link.RFCOMM in prefs.enabled && classic == null) runCatching {
                    classic = bt?.listenUsingInsecureRfcommWithServiceRecord("TossLane",service)?.also { serve(it,Link.RFCOMM) }
                }
                if (visible && SDK_INT >= 29 && Link.BLE in prefs.enabled && ble == null) runCatching {
                    ble = bt?.listenUsingInsecureL2capChannel()?.also { serve(it,Link.BLE) }
                }
                if (Link.BLE in prefs.enabled && e.open && !scanning) runCatching {
                    bt?.bluetoothLeScanner?.let {
                        it.startScan(listOf(ScanFilter.Builder().setServiceUuid(
                            ParcelUuid(bluetoothId("544f5353" + "0".repeat(24))),
                            ParcelUuid(bluetoothId("ffffffff" + "0".repeat(24)))).build()),
                            ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(), scan)
                        scanning = true
                    }
                }
                if (Link.BLE !in prefs.enabled && scanning) {
                    runCatching { bt?.bluetoothLeScanner?.stopScan(scan) }; scanning = false
                }
                val psm = if (SDK_INT >= 29) ble?.psm ?: 0 else 0
                val current = if (visible && Link.BLE in prefs.enabled)
                    e.discovery.id.value.take(28) + psm.toString(16).padStart(4,'0') else ""
                if (tag != current) runCatching {
                    val advertiser = bt?.bluetoothLeAdvertiser ?: return@runCatching
                    advertiser.stopAdvertising(advertise)
                    if (current.isNotEmpty()) advertiser.startAdvertising(
                        AdvertiseSettings.Builder().setConnectable(true).setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY).build(),
                        AdvertiseData.Builder().addServiceUuid(ParcelUuid(bluetoothId(current))).build(), advertise)
                    tag = current
                }
                if (SDK_INT >= 29) {
                    if (visible && Link.DIRECT in prefs.enabled) runCatching { aware?.start() } else aware?.close()
                }
                delay(2500)
            }
        }
    }
    fun ticket(): Ticket {
        if (ssid.isNotEmpty()) {
            handler.removeCallbacks(retire)
            handler.postDelayed(retire,130000)
        }
        return e.discovery.ticket(ssid,pass)
    }
    fun handoff(t: Ticket) {
        e.scope.launch {
            val peer = t.peer()
            host.recipient.value = null
            repeat(12) {
                if (e.discovery.peers.value.none { it.id == t.id }) delay(250)
            }
            val routes = e.discovery.peers.value.firstOrNull { it.id == t.id }?.routes.orEmpty()
            val combined = (routes + peer.routes).distinct()
            if (combined.isEmpty()) host.note.value = "No connection yet. Create a temporary network and scan its code."
            else host.send(peer.copy(routes = combined))
        }
    }
    fun dial(c: Candidate): Pipe {
        if (c.link == Link.NFC) return checkNotNull(tap)
        if (c.link == Link.DIRECT) {
            if (SDK_INT < 29) throw IOException("Aware unavailable")
            return checkNotNull(aware).dial(c)
        }
        if (c.link == Link.RFCOMM || c.link == Link.BLE) {
            val device = checkNotNull(bt).getRemoteDevice(c.address)
            val socket = if (c.link == Link.BLE && SDK_INT >= 29) device.createInsecureL2capChannel(c.port)
                         else device.createInsecureRfcommSocketToServiceRecord(service)
            val limit = e.scope.launch { delay(12000); runCatching { socket.close() } }
            try { socket.connect(); return RadioPipe(socket,c.link,e.scope) }
            catch (ex: Exception) { socket.close(); throw IOException(ex) }
            finally { limit.cancel() }
        }
        val net = network ?: cm.allNetworks.firstOrNull { n ->
            c.bind.isNotEmpty() && cm.getLinkProperties(n)?.linkAddresses?.any { it.address.hostAddress == c.bind } == true
        } ?: return dialTcp(c)
        val ip = literal(c.address)
        if (cm.getLinkProperties(net)?.linkAddresses?.none { onLink(ip,it.address) } != false) throw IOException("No local route")
        val sock = net.socketFactory.createSocket()
        try { sock.connect(InetSocketAddress(literal(c.address), c.port),3000); return Tcp(sock,c.link) }
        catch (ex: Exception) { sock.close(); throw IOException(ex) }
    }
    fun host() {
        if (e.settings.value.preferred == Link.DIRECT) { directGroup(); return }
        host.attempt("Hotspot unavailable. Enable nearby access or try Wi-Fi Direct in Advanced.") {
            check(Link.HOTSPOT in e.settings.value.enabled)
            wifi.startLocalOnlyHotspot(object : WifiManager.LocalOnlyHotspotCallback() {
                override fun onStarted(r: WifiManager.LocalOnlyHotspotReservation) {
                    hot = r
                    if (SDK_INT >= 30) { ssid = r.softApConfiguration.ssid.orEmpty(); pass = r.softApConfiguration.passphrase.orEmpty() }
                    else { ssid = r.wifiConfiguration?.SSID.orEmpty(); pass = r.wifiConfiguration?.preSharedKey.orEmpty() }
                    handler.postDelayed({ host.ticket.value = ticket() },1000)
                }
                override fun onFailed(reason: Int) { host.note.value = "Hotspot unavailable. Try Wi-Fi Direct in Advanced." }
                override fun onStopped() { hot = null; ssid = ""; pass = "" }
            },handler)
        }
    }
    private fun directGroup() {
        host.attempt("Wi-Fi Direct is unavailable. Select automatic connections in Advanced.") {
            val mgr = checkNotNull(app.getSystemService(WifiP2pManager::class.java))
            val channel = mgr.initialize(app, app.mainLooper, null)
            mgr.createGroup(channel,object : WifiP2pManager.ActionListener {
                override fun onSuccess() {
                    p2p = mgr to channel
                    handler.postDelayed({
                        mgr.requestGroupInfo(channel) { group ->
                            if (group != null && group.isGroupOwner) {
                                ssid = group.networkName; pass = group.passphrase
                                host.ticket.value = ticket()
                            } else host.note.value = "Group not ready. Try again."
                        }
                    },1800)
                }
                override fun onFailure(reason: Int) { host.note.value = "Wi-Fi Direct unavailable. Try a temporary hotspot." }
            })
        }
    }
    fun join(t: Ticket) {
        if (SDK_INT < 29) { host.note.value = "Automatic Wi-Fi joining needs Android 10. Try nearby sharing."; return }
        host.attempt("Could not join. Check permissions or use nearby sharing.") {
            require(Link.HOTSPOT in e.settings.value.enabled)
            val spec = WifiNetworkSpecifier.Builder().setSsid(t.wifi).setWpa2Passphrase(t.pass).build()
            val req = NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).setNetworkSpecifier(spec).build()
            val cb = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(n: Network) {
                    network = n
                    val peer = t.peer()
                    host.recipient.value = null
                    host.send(peer.copy(routes = peer.routes.map { it.copy(link = Link.HOTSPOT) }))
                }
                override fun onUnavailable() { host.note.value = "Wi-Fi connection declined. Try nearby sharing." }
            }
            handler.postDelayed(retire,130000)
            joining = cb
            cm.requestNetwork(req,cb,45000)
        }
    }
    fun leave() {
        handler.removeCallbacks(retire)
        joining?.let { runCatching { cm.unregisterNetworkCallback(it) } }
        network = null; joining = null
        hot?.close(); hot = null
        p2p?.let { (mgr, channel) -> runCatching { mgr.removeGroup(channel, null) } }
        p2p = null; ssid = ""; pass = ""
    }
    @Synchronized fun stop() {
        radio?.cancel(); radio = null
        runCatching { bt?.bluetoothLeScanner?.stopScan(scan) }
        runCatching { bt?.bluetoothLeAdvertiser?.stopAdvertising(advertise) }
        runCatching { classic?.close() }; classic = null
        runCatching { ble?.close() }; ble = null
        if (SDK_INT >= 29) aware?.close()
        leave()
    }
}
