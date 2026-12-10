package lane

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import java.io.Closeable
import java.net.*
import java.util.concurrent.ConcurrentHashMap
import javax.jmdns.*

fun now() = System.currentTimeMillis()
fun aliasOf(id: String): String {
    val colors = listOf("Amber", "Blue", "Coral", "Green", "Silver", "Red", "Jade", "Gold")
    val birds = listOf("Kite", "Finch", "Swift", "Owl", "Heron", "Robin", "Tern", "Jay")
    val n = id.drop(8).take(6).toInt(16)
    return colors[n % 8] + " " + birds[n / 8 % 8] + " " + (10 + n / 64 % 90)
}
fun addresses(): List<InetAddress> = runCatching {
    NetworkInterface.getNetworkInterfaces().toList().filter { it.isUp && !it.isLoopback && !it.isPointToPoint }
        .flatMap { it.inetAddresses.toList() }.filter { !it.isAnyLocalAddress && !it.isMulticastAddress }
        .sortedBy { it is Inet6Address }.take(16)
}.getOrDefault(emptyList())

@Serializable
data class Ticket(val id: String, val port: Int, val ips: List<String>, val key: String, val expires: Long,
                  val wifi: String = "", val pass: String = "", val bluetooth: String = "") {
    fun encode() = codec.encodeToString(this)
    fun peer(): Peer {
        require(idPattern.matches(id) && digestPattern.matches(key) && port in 1..65535)
        require(ips.size <= 16 && expires > now() - 30000)
        val routes = ips.flatMap { ip ->
            val a = literal(ip)
            require(!a.isMulticastAddress && !a.isAnyLocalAddress)
            if (a is Inet6Address && a.isLinkLocalAddress)
                addresses().filterIsInstance<Inet6Address>().filter { it.isLinkLocalAddress }.map {
                    Candidate(ip + "%" + it.scopeId, port, bind = it.hostAddress!!)
                }
            else listOf(Candidate(ip, port))
        }
        return Peer(id, aliasOf(id), routes, key)
    }
}
fun decodeTicket(text: String): Ticket {
    require(text.length < 4096)
    return codec.decodeFromString<Ticket>(text).also { it.peer() }
}

private const val SERVICE = "_tosslane._tcp.local."
class Discovery(private val scope: CoroutineScope, val port: Int, val enabled: Boolean) : Closeable {
    val id = MutableStateFlow("544f5353" + token(10) + "0000")
    val peers = MutableStateFlow<List<Peer>>(emptyList())
    private val seen = ConcurrentHashMap<Candidate, Pair<String, Long>>()
    private val instances = ConcurrentHashMap<String, JmDNS>()
    @Volatile var visible = true
    @Volatile var lan = true
    private var current: Ticket? = null
    private var refreshAt = now() + 900000
    @Synchronized fun ticket(wifi: String = "", pass: String = "", bt: String = ""): Ticket {
        val ips = addresses().filter { !it.isLoopbackAddress }.map { it.hostAddress!!.substringBefore('%') }
        return Ticket(id.value, port, ips, token(), now() + 120000, wifi, pass, bt).also { current = it }
    }
    @Synchronized fun redeem(): String {
        val t = current ?: return ""
        current = null
        return if (t.expires > now() && t.id == id.value) t.key else ""
    }
    fun found(id: String, route: Candidate, ttl: Long = 20000) {
        if (!idPattern.matches(id) || id == this.id.value || route.port !in 1..65535) return
        if (seen.size < 256 || seen.containsKey(route)) seen[route] = id to now() + ttl
    }
    private fun start(local: InetAddress, tag: String) {
        val name = "tl-" + id.value
        // Pass a named address. JmDNS otherwise asks the system resolver for a PTR.
        val addr = if (local is Inet6Address) Inet6Address.getByAddress(name, local.address, local.scopeId)
            else InetAddress.getByAddress(name, local.address)
        val dns = JmDNS.create(addr, name)
        if (!scope.isActive) { dns.close(); return }
        instances[tag] = dns
        dns.addServiceListener(SERVICE, object : ServiceListener {
            override fun serviceAdded(event: ServiceEvent) = dns.requestServiceInfo(SERVICE, event.name, true)
            override fun serviceRemoved(event: ServiceEvent) {
                seen.entries.removeIf { it.value.first == event.name && it.key.bind == local.hostAddress }
            }
            override fun serviceResolved(event: ServiceEvent) = record(event.info, local)
        })
        if (visible) dns.registerService(ServiceInfo.create(SERVICE, id.value, port, "v=1"))
    }
    private fun record(info: ServiceInfo, local: InetAddress) {
        for (a in info.inetAddresses) {
            if (!onLink(a,local)) continue
            if ((a is Inet6Address) != (local is Inet6Address) || a.isMulticastAddress || a.isAnyLocalAddress) continue
            val host = if (a is Inet6Address && a.isLinkLocalAddress && local is Inet6Address)
                a.hostAddress!!.substringBefore('%') + "%" + local.scopeId else a.hostAddress!!
            found(info.name, Candidate(host, info.port, bind = local.hostAddress!!))
        }
    }
    fun run() = scope.launch(Dispatchers.IO) {
        while (isActive) {
            if (now() >= refreshAt) { id.value = "544f5353" + token(10) + "0000"; refreshAt = now() + 900000 }
            val targets = if (enabled && lan) addresses().associateBy { it.hostAddress + id.value + visible } else emptyMap()
            for (tag in instances.keys - targets.keys) instances.remove(tag)?.let { launch { it.close() } }
            for ((tag, addr) in targets) {
                val instance = instances[tag]
                if (instance == null) runCatching { start(addr, tag) }
                else runCatching { instance.list(SERVICE, 10).forEach { record(it, addr) } }
            }
            seen.entries.removeIf { it.value.second <= now() }
            peers.value = seen.entries.groupBy { it.value.first }.map { (key, entries) ->
                Peer(key, aliasOf(key), entries.map { it.key })
            }.sortedBy { it.alias }
            delay(1500)
        }
    }
    override fun close() { instances.values.forEach { runCatching { it.close() } }; instances.clear() }
}

// DNS-SD records can be spoofed. Do not dial an advertised address outside
// the interface network, even if a default route happens to exist.
fun onLink(remote: InetAddress, local: InetAddress): Boolean {
    if (remote.address.size != local.address.size) return false
    if (remote.isLoopbackAddress) return local.isLoopbackAddress
    val prefix = runCatching { NetworkInterface.getByInetAddress(local)?.interfaceAddresses
        ?.firstOrNull { it.address == local }?.networkPrefixLength?.toInt() }.getOrNull() ?: return false
    if (prefix <= 0) return false
    val a = remote.address
    val b = local.address
    return (0 until prefix).all { bit ->
        val mask = 128 ushr (bit % 8)
        (a[bit/8].toInt() and mask) == (b[bit/8].toInt() and mask)
    }
}
