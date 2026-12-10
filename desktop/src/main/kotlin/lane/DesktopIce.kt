package lane

import dev.onvoid.webrtc.*
import java.util.concurrent.CompletableFuture
import java.io.IOException

class DesktopIce : Ice {
    override fun permitted(policy: Internet): Boolean {
        if (!policy.enabled) return false
        if (policy.metered) return true
        return runCatching {
            if (System.getProperty("os.name").startsWith("Windows")) {
                val script = "[Windows.Networking.Connectivity.NetworkInformation,Windows.Networking.Connectivity,ContentType=WindowsRuntime]::GetInternetConnectionProfile().GetConnectionCost().NetworkCostType"
                ProcessBuilder("powershell","-NoProfile","-Command",script).start().inputStream.bufferedReader().readText().trim() == "Unrestricted"
            } else {
                val cmd = ProcessBuilder("nmcli","-g","GENERAL.METERED","device","show")
                cmd.environment()["LC_ALL"] = "C"
                val lines = cmd.start().inputStream.bufferedReader().readLines().filter { it.isNotBlank() }
                lines.isNotEmpty() && lines.all { it.startsWith("no") }
            }
        }.getOrDefault(false)
    }
    override fun connect(signal: Channel, caller: Boolean, policy: Internet, relay: Boolean): Pipe {
        require(permitted(policy) && policy.valid(relay))
        val factory = PeerConnectionFactory()
        val pipe = DataPipe(relay)
        val config = RTCConfiguration()
        val url = if (relay) policy.turn else policy.stun
        if (url.isNotBlank()) config.iceServers.add(RTCIceServer().apply {
            urls.add(url)
            if (relay) { username = policy.username; password = policy.credential }
        })
        if (relay) config.iceTransportPolicy = RTCIceTransportPolicy.RELAY
        val pc = factory.createPeerConnection(config, object : PeerConnectionObserver {
            override fun onIceCandidate(candidate: RTCIceCandidate) {}
            override fun onIceGatheringChange(state: RTCIceGatheringState) {
                if (state == RTCIceGatheringState.COMPLETE) pipe.gathered.complete(Unit)
            }
        })
        val dc = pc.createDataChannel("TossLane/1", RTCDataChannelInit().apply { negotiated = true; id = 2; ordered = true })
        pipe.transmit = { dc.send(RTCDataChannelBuffer(it,true)) }
        pipe.buffered = { dc.bufferedAmount }
        pipe.dispose = { dc.unregisterObserver(); dc.close(); dc.dispose(); pc.close(); factory.dispose() }
        dc.registerObserver(object : RTCDataChannelObserver {
            override fun onBufferedAmountChange(sentDataSize: Long) {}
            override fun onStateChange() {
                if (dc.state == RTCDataChannelState.OPEN) pipe.opened.complete(Unit)
                if (dc.state == RTCDataChannelState.CLOSED) pipe.end()
            }
            override fun onMessage(buffer: RTCDataChannelBuffer) { if (buffer.binary) pipe.deliver(buffer.data) }
        })
        fun set(desc: RTCSessionDescription, local: Boolean) {
            val done = CompletableFuture<Unit>()
            val callback = object : SetSessionDescriptionObserver {
                override fun onSuccess() { done.complete(Unit) }
                override fun onFailure(error: String) { done.completeExceptionally(IOException()) }
            }
            if (local) pc.setLocalDescription(desc,callback) else pc.setRemoteDescription(desc,callback)
            done.awaitRtc()
        }
        return rtcHandshake(signal,pipe,caller,local = {
            val done = CompletableFuture<RTCSessionDescription>()
            val cb = object : CreateSessionDescriptionObserver {
                override fun onSuccess(description: RTCSessionDescription) { done.complete(description) }
                override fun onFailure(error: String) { done.completeExceptionally(IOException()) }
            }
            if (caller) pc.createOffer(RTCOfferOptions(),cb) else pc.createAnswer(RTCAnswerOptions(),cb)
            set(done.awaitRtc(),true)
            pipe.gathered.awaitRtc()
            pc.localDescription.sdp
        }, remote = { set(RTCSessionDescription(if (caller) RTCSdpType.ANSWER else RTCSdpType.OFFER,it),false) })
    }
}
