@file:Suppress("MissingPermission")
package lane

import android.net.*
import android.net.wifi.aware.*
import android.os.Handler
import android.os.Looper
import java.io.*
import java.net.*
import java.security.*
import java.security.spec.*
import java.util.concurrent.*
import javax.crypto.KeyAgreement

// Wi-Fi Aware service-specific info contains only the rotating discovery ID.
// The NDP passphrase is derived from ephemeral public keys. Peer authentication
// is still performed inside TossLane, exactly as on a shared LAN.
@androidx.annotation.RequiresApi(29)
class Aware(val phone: Phone) : Closeable {
    private val e = phone.engine
    private val cm = phone.app.getSystemService(ConnectivityManager::class.java)
    private val mgr = phone.app.getSystemService(WifiAwareManager::class.java)
    private val handler = Handler(Looper.getMainLooper())
    private var tag = ""
    private var session: WifiAwareSession? = null
    private var publish: PublishDiscoverySession? = null
    private var subscribe: SubscribeDiscoverySession? = null
    private val peers = ConcurrentHashMap<String, PeerHandle>()
    private val requests = ConcurrentHashMap.newKeySet<ConnectivityManager.NetworkCallback>()
    private val keys = ConcurrentHashMap<PeerHandle, KeyPair>()
    private val results = ConcurrentHashMap<PeerHandle, CompletableFuture<Pair<Network,WifiAwareNetworkInfo>>>()
    private fun newKey() = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
    @Synchronized fun start() {
        if (mgr?.isAvailable != true) return
        val id = e.discovery.id.value
        if (tag == id) {
            peers.keys.forEach { e.discovery.found(it, Candidate(it,1,Link.DIRECT)) }
            return
        }
        close()
        tag = id
        mgr.attach(object : AttachCallback() {
            override fun onAttachFailed() { tag = "" }
            override fun onAttached(s: WifiAwareSession) {
                if (tag != id) { s.close(); return }
                session = s
                s.publish(PublishConfig.Builder().setServiceName("TossLane").setServiceSpecificInfo(id.toByteArray()).build(),
                    object : DiscoverySessionCallback() {
                        override fun onPublishStarted(p: PublishDiscoverySession) { publish = p }
                        override fun onMessageReceived(peer: PeerHandle, msg: ByteArray) {
                            val p = publish ?: return
                            if (requests.size >= 4 || msg.size !in 64..128) return
                            runCatching {
                                val kp = newKey()
                                request(p,peer,kp,msg,true)
                                p.sendMessage(peer,2,kp.public.encoded)
                            }
                        }
                    },handler)
                s.subscribe(SubscribeConfig.Builder().setServiceName("TossLane").build(), object : DiscoverySessionCallback() {
                    override fun onSubscribeStarted(s: SubscribeDiscoverySession) { subscribe = s }
                    override fun onServiceDiscovered(peer: PeerHandle, info: ByteArray, filter: MutableList<ByteArray>) {
                        val remote = info.decodeToString()
                        if (idPattern.matches(remote) && peers.size < 80) peers[remote] = peer
                    }
                    override fun onMessageReceived(peer: PeerHandle, msg: ByteArray) {
                        val k = keys.remove(peer) ?: return
                        runCatching { request(checkNotNull(subscribe),peer,k,msg,false) }
                    }
                },handler)
            }
        },handler)
    }
    private fun request(s: DiscoverySession, peer: PeerHandle, kp: KeyPair, msg: ByteArray, server: Boolean) {
        val shared = KeyAgreement.getInstance("ECDH").apply {
            init(kp.private)
            doPhase(KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(msg)),true)
        }.generateSecret().hash().take(48)
        val spec = WifiAwareNetworkSpecifier.Builder(s,peer).setPskPassphrase(shared)
        if (server) spec.setPort(e.discovery.port)
        val req = NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI_AWARE)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).setNetworkSpecifier(spec.build()).build()
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onCapabilitiesChanged(n: Network, caps: NetworkCapabilities) {
                val info = caps.transportInfo as? WifiAwareNetworkInfo ?: return
                if (!server && info.port > 0) results[peer]?.complete(n to info)
            }
            override fun onLost(n: Network) { release(this) }
            override fun onUnavailable() { release(this) }
        }
        requests.add(cb)
        cm.requestNetwork(req, cb, 18000)
        handler.postDelayed({ if (!e.status.value.active) release(cb) },45000)
    }
    fun dial(route: Candidate): Pipe {
        val peer = peers[route.address] ?: throw IOException()
        val future = CompletableFuture<Pair<Network,WifiAwareNetworkInfo>>()
        results[peer] = future
        try {
            val key = newKey()
            keys[peer] = key
            subscribe?.sendMessage(peer,1,key.public.encoded) ?: throw IOException()
            val (n,info) = future.get(19,TimeUnit.SECONDS)
            val socket = n.socketFactory.createSocket()
            socket.connect(InetSocketAddress(info.peerIpv6Addr,info.port),3000)
            return Tcp(socket, Link.DIRECT)
        } catch (ex: Exception) { throw IOException(ex) }
        finally { results.remove(peer); keys.remove(peer) }
    }
    fun release(cb: ConnectivityManager.NetworkCallback) {
        if (requests.remove(cb)) runCatching { cm.unregisterNetworkCallback(cb) }
    }
    override fun close() {
        requests.toList().forEach(::release)
        peers.clear()
        session?.close(); session = null; subscribe = null; publish = null; tag = ""
    }
}
