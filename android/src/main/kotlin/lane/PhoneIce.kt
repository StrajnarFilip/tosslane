package lane

import android.net.ConnectivityManager
import java.io.IOException
import java.util.concurrent.CompletableFuture
import org.webrtc.*

class PhoneIce(val app: PhoneApp) : Ice {
    override fun permitted(policy: Internet) = policy.enabled &&
        (policy.metered || !app.getSystemService(ConnectivityManager::class.java).isActiveNetworkMetered)
    private val factory by lazy {
        PeerConnectionFactory.initialize(PeerConnectionFactory.InitializationOptions.builder(app)
            .setEnableInternalTracer(false).createInitializationOptions())
        PeerConnectionFactory.builder().createPeerConnectionFactory()
    }
    override fun connect(signal: Channel, caller: Boolean, policy: Internet, relay: Boolean): Pipe {
        require(policy.valid(relay) && permitted(policy))
        val url = if (relay) policy.turn else policy.stun
        val servers = if (url.isEmpty()) emptyList() else listOf(PeerConnection.IceServer.builder(url).apply {
            if (relay) { setUsername(policy.username); setPassword(policy.credential) }
        }.createIceServer())
        val config = PeerConnection.RTCConfiguration(servers)
        if (relay) config.iceTransportsType = PeerConnection.IceTransportsType.RELAY
        val pipe = DataPipe(relay)
        val pc = checkNotNull(factory.createPeerConnection(config,object : PeerConnection.Observer {
            override fun onSignalingChange(state: PeerConnection.SignalingState) {}
            override fun onIceConnectionChange(state: PeerConnection.IceConnectionState) {}
            override fun onIceConnectionReceivingChange(value: Boolean) {}
            override fun onIceCandidate(candidate: IceCandidate) {}
            override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>) {}
            override fun onAddStream(stream: MediaStream) {}
            override fun onRemoveStream(stream: MediaStream) {}
            override fun onDataChannel(channel: DataChannel) {}
            override fun onRenegotiationNeeded() {}
            override fun onIceGatheringChange(state: PeerConnection.IceGatheringState) {
                if (state == PeerConnection.IceGatheringState.COMPLETE) pipe.gathered.complete(Unit)
            }
        }))
        val dc = pc.createDataChannel("TossLane/1",DataChannel.Init().apply { negotiated = true; ordered = true; id = 2 })
        pipe.transmit = { if (!dc.send(DataChannel.Buffer(it,true))) throw IOException() }
        pipe.buffered = { dc.bufferedAmount() }
        pipe.dispose = { dc.unregisterObserver(); dc.close(); dc.dispose(); pc.close(); pc.dispose() }
        dc.registerObserver(object : DataChannel.Observer {
            override fun onBufferedAmountChange(previousAmount: Long) {}
            override fun onStateChange() {
                if (dc.state() == DataChannel.State.OPEN) pipe.opened.complete(Unit)
                if (dc.state() == DataChannel.State.CLOSED) pipe.end()
            }
            override fun onMessage(buffer: DataChannel.Buffer) { if (buffer.binary) pipe.deliver(buffer.data) }
        })
        class Callback : SdpObserver {
            val done = CompletableFuture<Unit>()
            val created = CompletableFuture<SessionDescription>()
            override fun onCreateSuccess(s: SessionDescription) { created.complete(s) }
            override fun onSetSuccess() { done.complete(Unit) }
            override fun onCreateFailure(s: String) { created.completeExceptionally(IOException()) }
            override fun onSetFailure(s: String) { done.completeExceptionally(IOException()) }
        }
        return rtcHandshake(signal,pipe,caller,local = {
            val callback = Callback()
            if (caller) pc.createOffer(callback,MediaConstraints()) else pc.createAnswer(callback,MediaConstraints())
            pc.setLocalDescription(callback,callback.created.awaitRtc())
            callback.done.awaitRtc()
            pipe.gathered.awaitRtc()
            pc.localDescription.description
        },remote = {
            val callback = Callback()
            pc.setRemoteDescription(callback,SessionDescription(if (caller) SessionDescription.Type.ANSWER else SessionDescription.Type.OFFER,it))
            callback.done.awaitRtc()
        })
    }
}
