package com.privatevault.app

import android.content.Context
import android.util.Log
import org.webrtc.DataChannel
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

// One WebRTC peer connection with one ordered data channel (Stage 5B,
// docs/PHASE5B_DESIGN.md Section 4; Stage 5C1 framing in
// docs/PHASE5C1_DESIGN.md Section 7.3). The recipient creates the channel
// and receives the copy in binary frames; the owner answers and sends it.
// Text frames are the control messages of 7.3, handed up as they are.
// Signaling goes out through the callbacks; the caller verifies and feeds
// the peer's messages back in. Logs carry states, counts and candidate
// types, never SDP or addresses.
class PeerSession(
    context: Context,
    iceServers: List<IceServerSpec>,
    forceRelay: Boolean,
    private val events: Events,
    private val say: (String) -> Unit
) {
    interface Events {
        fun onLocalDescription(sdp: SessionDescription)
        fun onLocalCandidate(c: IceCandidate)
        fun onChannelOpen()
        fun onChannelClosed()
        fun onIceFailed()
        // The receiver's payload is complete: size and hash as received.
        fun onPayloadComplete(size: Long, sha256Hex: String)
        // A text frame: one control message of Section 7.3, unparsed.
        fun onControl(text: String)
        // ICE went to disconnected or back to connected after the channel opened.
        fun onIceDisconnected(disconnected: Boolean)
    }

    companion object {
        const val TAG = "PrivateVault"
        const val CHUNK = 16 * 1024
        const val HIGH_WATER = 1L shl 20
        const val STALL_MS = 5L
        const val STATS_WAIT_MS = 5_000L
        const val STUN = "stun:stun.cloudflare.com:3478"
        @Volatile private var initialized = false

        @Synchronized
        fun init(context: Context) {
            if (initialized) return
            PeerConnectionFactory.initialize(
                PeerConnectionFactory.InitializationOptions.builder(context.applicationContext).createInitializationOptions()
            )
            initialized = true
        }
    }

    private val factory: PeerConnectionFactory
    private val pc: PeerConnection
    @Volatile private var channel: DataChannel? = null
    @Volatile private var channelObserverSet = false
    private val pending = ArrayList<IceCandidate>()
    @Volatile private var remoteSet = false
    @Volatile var closed = false
        private set

    // Receiving side. The bytes are kept only when the caller asked for them
    // (the copy of Stage 5C1); the 5B measurement hashed them in flight.
    @Volatile private var expectedSize = -1L
    private var kept: ByteArray? = null
    private val received = AtomicLong(0)
    private val digest = MessageDigest.getInstance("SHA-256")
    @Volatile private var receiveDone = false
    @Volatile var firstByteAtMs = -1L
        private set

    init {
        init(context)
        factory = PeerConnectionFactory.builder().createPeerConnectionFactory()
        val servers = ArrayList<PeerConnection.IceServer>()
        servers.add(PeerConnection.IceServer.builder(STUN).createIceServer())
        for (s in iceServers) {
            val b = PeerConnection.IceServer.builder(s.urls)
            if (s.username != null) b.setUsername(s.username)
            if (s.credential != null) b.setPassword(s.credential)
            servers.add(b.createIceServer())
        }
        val config = PeerConnection.RTCConfiguration(servers)
        config.sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
        if (forceRelay) config.iceTransportsType = PeerConnection.IceTransportsType.RELAY
        pc = factory.createPeerConnection(config, object : PeerConnection.Observer {
            override fun onSignalingChange(s: PeerConnection.SignalingState) {}
            override fun onIceConnectionChange(s: PeerConnection.IceConnectionState) {
                say("ice: ${s.name.lowercase()}")
                if (s == PeerConnection.IceConnectionState.FAILED) events.onIceFailed()
                if (s == PeerConnection.IceConnectionState.DISCONNECTED) events.onIceDisconnected(true)
                if (s == PeerConnection.IceConnectionState.CONNECTED || s == PeerConnection.IceConnectionState.COMPLETED) events.onIceDisconnected(false)
            }
            override fun onIceConnectionReceivingChange(b: Boolean) {}
            override fun onIceGatheringChange(s: PeerConnection.IceGatheringState) {}
            override fun onIceCandidate(c: IceCandidate) {
                say("ice: local candidate ${typeOf(c)}")
                events.onLocalCandidate(c)
            }
            override fun onIceCandidatesRemoved(c: Array<out IceCandidate>) {}
            override fun onAddStream(s: MediaStream) {}
            override fun onRemoveStream(s: MediaStream) {}
            override fun onDataChannel(dc: DataChannel) { attach(dc) }
            override fun onRenegotiationNeeded() {}
        }) ?: throw IllegalStateException("peer connection not created")
    }

    private fun typeOf(c: IceCandidate): String {
        val p = c.sdp.split(" ")
        val i = p.indexOf("typ")
        return if (i >= 0 && i + 1 < p.size) p[i + 1] else "?"
    }

    private fun attach(dc: DataChannel) {
        channel = dc
        if (channelObserverSet) return
        channelObserverSet = true
        dc.registerObserver(object : DataChannel.Observer {
            override fun onBufferedAmountChange(previous: Long) {}
            override fun onStateChange() {
                val st = dc.state()
                say("channel: ${st.name.lowercase()}")
                if (st == DataChannel.State.OPEN) events.onChannelOpen()
                if (st == DataChannel.State.CLOSED) events.onChannelClosed()
            }
            override fun onMessage(b: DataChannel.Buffer) { receive(b) }
        })
    }

    private class Sdp(val onCreated: ((SessionDescription) -> Unit)? = null, val onSet: (() -> Unit)? = null, val say: (String) -> Unit) : SdpObserver {
        override fun onCreateSuccess(sdp: SessionDescription) { onCreated?.invoke(sdp) }
        override fun onSetSuccess() { onSet?.invoke() }
        override fun onCreateFailure(error: String?) { say("sdp: create failed") }
        override fun onSetFailure(error: String?) { say("sdp: set failed") }
    }

    // Viewer: creates the channel and the offer; the offer goes out through
    // onLocalDescription once it is the local description.
    fun offer() {
        val init = DataChannel.Init()
        init.ordered = true
        attach(pc.createDataChannel("pv", init))
        pc.createOffer(Sdp(onCreated = { sdp ->
            pc.setLocalDescription(Sdp(onSet = { events.onLocalDescription(sdp) }, say = say), sdp)
        }, say = say), MediaConstraints())
    }

    // Owner: the peer's offer in, the answer out through onLocalDescription.
    fun answer(offer: String) {
        setRemote(SessionDescription(SessionDescription.Type.OFFER, offer)) {
            pc.createAnswer(Sdp(onCreated = { sdp ->
                pc.setLocalDescription(Sdp(onSet = { events.onLocalDescription(sdp) }, say = say), sdp)
            }, say = say), MediaConstraints())
        }
    }

    fun acceptAnswer(answer: String) {
        setRemote(SessionDescription(SessionDescription.Type.ANSWER, answer)) {}
    }

    private fun setRemote(sdp: SessionDescription, then: () -> Unit) {
        pc.setRemoteDescription(Sdp(onSet = {
            synchronized(pending) {
                remoteSet = true
                for (c in pending) pc.addIceCandidate(c)
                pending.clear()
            }
            then()
        }, say = say), sdp)
    }

    fun addRemoteCandidate(c: IceCandidate) {
        synchronized(pending) {
            if (remoteSet) pc.addIceCandidate(c) else pending.add(c)
        }
    }

    // Receiver: how many bytes to expect, from the answer; keep collects
    // them for takeReceived.
    fun expect(size: Long, keep: Boolean = false) {
        expectedSize = size
        if (keep && size in 1..(64L shl 20)) kept = ByteArray(size.toInt())
        if (size == 0L) finishReceive()
    }

    // The collected bytes, once; null when not kept or not complete.
    fun takeReceived(): ByteArray? {
        val k = kept ?: return null
        kept = null
        return if (receiveDone && received.get() == k.size.toLong()) k else null
    }

    private fun receive(b: DataChannel.Buffer) {
        if (!b.binary) {
            val bytes = ByteArray(b.data.remaining())
            b.data.get(bytes)
            events.onControl(String(bytes, Charsets.UTF_8).take(256))
            return
        }
        if (receiveDone) return
        if (firstByteAtMs < 0) firstByteAtMs = System.currentTimeMillis()
        val data = b.data
        val n = data.remaining()
        val k = kept
        if (k != null) {
            val off = received.get()
            val room = k.size - off
            val take = if (room > 0) minOf(n.toLong(), room).toInt() else 0
            if (take > 0) data.duplicate().get(k, off.toInt(), take)
        }
        digest.update(data)
        val total = received.addAndGet(n.toLong())
        if (expectedSize >= 0 && total >= expectedSize) finishReceive()
    }

    private fun finishReceive() {
        if (receiveDone) return
        receiveDone = true
        val hex = digest.digest().joinToString("") { "%02x".format(it) }
        events.onPayloadComplete(received.get(), hex)
    }

    val bytesReceived: Long get() = received.get()

    // Sender: streams the payload in 16 KiB frames, pausing at the high water
    // mark. Returns the number of stalls, or -1 when the channel went away.
    fun send(payload: ByteArray): Int {
        val dc = channel ?: return -1
        var stalls = 0
        var off = 0
        while (off < payload.size) {
            if (closed || dc.state() != DataChannel.State.OPEN) return -1
            if (dc.bufferedAmount() > HIGH_WATER) {
                stalls++
                Thread.sleep(STALL_MS)
                continue
            }
            val len = minOf(CHUNK, payload.size - off)
            if (!dc.send(DataChannel.Buffer(ByteBuffer.wrap(payload, off, len), true))) return -1
            off += len
        }
        return stalls
    }

    // One control message as a text frame. False when the channel is gone.
    fun sendControl(text: String): Boolean {
        val dc = channel ?: return false
        if (closed || dc.state() != DataChannel.State.OPEN) return false
        return dc.send(DataChannel.Buffer(ByteBuffer.wrap(text.toByteArray(Charsets.UTF_8)), false))
    }

    val channelOpen: Boolean get() = !closed && channel?.state() == DataChannel.State.OPEN

    // Waits until the send queue is empty or the deadline passes.
    fun drain(timeoutMs: Long): Boolean {
        val dc = channel ?: return false
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (closed || dc.state() != DataChannel.State.OPEN) return false
            if (dc.bufferedAmount() == 0L) return true
            Thread.sleep(20)
        }
        return false
    }

    // The selected candidate pair as "<network>:<local type>/<remote type> <protocol>"
    // with " relay-<protocol>" when the local side is a relay candidate, and
    // the round trip in ms; "unknown" when no pair succeeded.
    fun path(): String {
        val latch = CountDownLatch(1)
        var out = "unknown"
        pc.getStats { report ->
            val stats = report.statsMap
            val pair = stats.values.firstOrNull { it.type == "candidate-pair" && it.members["nominated"] == true && it.members["state"] == "succeeded" }
                ?: stats.values.firstOrNull { it.type == "candidate-pair" && it.members["state"] == "succeeded" }
            if (pair != null) {
                val local = stats[pair.members["localCandidateId"] as? String]?.members
                val remote = stats[pair.members["remoteCandidateId"] as? String]?.members
                val rtt = ((pair.members["currentRoundTripTime"] as? Double) ?: -1.0).let { (it * 1000).toInt() }
                out = "${local?.get("networkType") ?: "?"}:${local?.get("candidateType")}/${remote?.get("candidateType")} ${local?.get("protocol")}" +
                    (local?.get("relayProtocol")?.let { " relay-$it" } ?: "") + " rtt=${rtt}ms"
            }
            latch.countDown()
        }
        latch.await(STATS_WAIT_MS, TimeUnit.MILLISECONDS)
        return out
    }

    fun close() {
        if (closed) return
        closed = true
        try {
            channel?.close()
        } catch (e: IllegalStateException) {
        }
        pc.close()
        pc.dispose()
        factory.dispose()
    }
}
