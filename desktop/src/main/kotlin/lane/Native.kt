package lane

import java.io.File
import java.util.concurrent.TimeUnit
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec
import com.sun.jna.platform.win32.Crypt32Util
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first

object DesktopKey : KeyProvider {
    override fun key(home: File): SecretKey {
        if (!System.getProperty("os.name").startsWith("Windows")) return FileKey.key(home)
        val file = File(home, "vault.dpapi")
        if (!file.exists()) durable(file, Crypt32Util.cryptProtectData(ByteArray(32).also(random::nextBytes)))
        return SecretKeySpec(Crypt32Util.cryptUnprotectData(file.readBytes()), "AES")
    }
}

object TemporaryWifi {
    private var cleanup: (() -> Unit)? = null
    private fun runCommand(vararg args: String) {
        val p = ProcessBuilder(*args).redirectOutput(ProcessBuilder.Redirect.DISCARD)
            .redirectError(ProcessBuilder.Redirect.DISCARD).start()
        if (!p.waitFor(40, TimeUnit.SECONDS)) { p.destroyForcibly(); error("Network timed out") }
        check(p.exitValue() == 0)
    }
    @Synchronized fun close() { cleanup?.let { runCatching(it) }; cleanup = null }
    @Synchronized fun host(e: Engine): Ticket {
        close()
        val name = "TossLane-" + token(5)
        val ssid: String
        val pass: String
        try {
            if (Radio.windows) {
                val process = ProcessBuilder(File(Radio.native,"LaneBridge.exe").path,"host")
                    .redirectError(ProcessBuilder.Redirect.DISCARD).start()
                cleanup = { process.outputStream.close(); if (!process.waitFor(2, TimeUnit.SECONDS)) process.destroy() }
                val reader = process.inputStream.bufferedReader()
                ssid = checkNotNull(reader.readLine())
                pass = checkNotNull(reader.readLine())
            } else {
                runCommand("nmcli","device","wifi","hotspot","con-name",name,"ssid",name)
                cleanup = { runCommand("nmcli","connection","delete",name) }
                runCommand("nmcli","connection","modify",name,"connection.autoconnect","no")
                val p = ProcessBuilder("nmcli","--show-secrets","--escape","no","-g","802-11-wireless-security.psk","connection","show",name).start()
                ssid = name
                pass = p.inputStream.bufferedReader().readText().trim()
            }
            require(pass.length in 8..63)
            Thread.sleep(1500)
            scheduleCleanup(e)
            return e.discovery.ticket(ssid,pass)
        } catch (ex: Exception) { close(); throw ex }
    }
    private fun scheduleCleanup(e: Engine) {
        val current = cleanup
        e.scope.launch {
            withTimeoutOrNull(130000) { e.status.first { it.active } }
            e.status.first { !it.active }
            if (cleanup === current) close()
        }
    }
    @Synchronized fun join(t: Ticket, e: Engine) {
        close()
        require(t.wifi.length in 1..32 && t.pass.length in 8..63)
        require((t.wifi + t.pass).none { it.isISOControl() })
        val name = "TossLane-" + token(8)
        val secret = File(e.store.home, name + ".xml")
        try {
            if (System.getProperty("os.name").startsWith("Windows")) {
                fun escape(s: String) = s.replace("&","&amp;").replace("<","&lt;").replace(">","&gt;")
                val xml = """<?xml version="1.0"?>
                    <WLANProfile xmlns="http://www.microsoft.com/networking/WLAN/profile/v1">
                    <name>$name</name><SSIDConfig><SSID><name>${escape(t.wifi)}</name></SSID></SSIDConfig>
                    <connectionType>ESS</connectionType><connectionMode>manual</connectionMode>
                    <MSM><security><authEncryption><authentication>WPA2PSK</authentication><encryption>AES</encryption>
                    <useOneX>false</useOneX></authEncryption><sharedKey><keyType>passPhrase</keyType>
                    <protected>false</protected><keyMaterial>${escape(t.pass)}</keyMaterial></sharedKey></security></MSM></WLANProfile>"""
                durable(secret, xml.toByteArray())
                runCommand("netsh","wlan","add","profile","filename=" + secret.path,"user=current")
                cleanup = { runCommand("netsh","wlan","delete","profile","name=$name") }
                runCommand("netsh","wlan","connect","name=$name")
                Thread.sleep(5500)
            } else {
                durable(secret, ("802-11-wireless-security.psk:" + t.pass + "\n").toByteArray())
                runCommand("nmcli","connection","add","save","no","type","wifi","con-name",name,
                    "ifname","*","ssid",t.wifi,"autoconnect","no","wifi-sec.key-mgmt","wpa-psk",
                    "wifi-sec.psk-flags","2","ipv4.never-default","yes","ipv6.never-default","yes")
                cleanup = { runCommand("nmcli","connection","delete",name) }
                runCommand("nmcli","connection","up",name,"passwd-file",secret.path)
            }
            scheduleCleanup(e)
        } catch (ex: Exception) { close(); throw ex }
        finally { secret.delete() }
    }
}
