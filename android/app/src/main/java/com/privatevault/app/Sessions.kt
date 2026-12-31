package com.privatevault.app

import android.content.Context
import android.util.Log
import org.json.JSONObject
import org.webrtc.IceCandidate
import org.webrtc.SessionDescription
import java.io.File
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

// The two sides of one connection (Stage 5B, docs/PHASE5B_DESIGN.md
// Sections 6, 10, 13). Every callback from the signaling socket and from
// WebRTC becomes an event on one queue, drained by the thread that runs the
// session, so the verifier and the peer connection are touched from one
// thread. Result lines carry timings, reason words and candidate types.

private sealed class Ev {
    class Msg(val m: JSONObject) : Ev()
    class Closed(val reason: String) : Ev()
    class LocalSdp(val sdp: SessionDescription) : Ev()
    class LocalCand(val c: IceCandidate) : Ev()
    object ChannelOpen : Ev()
    object ChannelClosed : Ev()
    object IceFailed : Ev()
    class PayloadDone(val size: Long, val hash: String) : Ev()
    object Cancelled : Ev()
}

private class EventQueue : SignalingListener, PeerSession.Events {
    val q = LinkedBlockingQueue<Ev>()
    override fun onMessage(message: JSONObject) { q.add(Ev.Msg(message)) }
    override fun onClosed(reason: String) { q.add(Ev.Closed(reason)) }
    override fun onLocalDescription(sdp: SessionDescription) { q.add(Ev.LocalSdp(sdp)) }
    override fun onLocalCandidate(c: IceCandidate) { q.add(Ev.LocalCand(c)) }
    override fun onChannelOpen() { q.add(Ev.ChannelOpen) }
    override fun onChannelClosed() { q.add(Ev.ChannelClosed) }
    override fun onIceFailed() { q.add(Ev.IceFailed) }
    override fun onPayloadComplete(size: Long, sha256Hex: String) { q.add(Ev.PayloadDone(size, sha256Hex)) }

    fun cancel() { q.add(Ev.Cancelled) }

    fun poll(deadlineMs: Long): Ev? {
        val wait = deadlineMs - System.currentTimeMillis()
        if (wait <= 0) return null
        return q.poll(wait, TimeUnit.MILLISECONDS)
    }
}

object Sessions {
    const val TAG = "PrivateVault"
    const val READY_WAIT_MS = 20_000L
    const val CHANNEL_WAIT_MS = 20_000L
    const val PAYLOAD_WAIT_MS = 120_000L
    const val SERVE_IDLE_MS = 60_000L
    const val DEFAULT_PAYLOAD = 1L shl 20
    const val MAX_PAYLOAD = 5L shl 20

    fun newSid(): String = ByteArray(16).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }

    fun sha256Hex(b: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }

    fun candidateBody(c: IceCandidate): JSONObject = JSONObject().put("mid", c.sdpMid).put("mline", c.sdpMLineIndex).put("cand", c.sdp)

    fun candidateOf(b: JSONObject): IceCandidate? {
        val cand = b.optString("cand", "")
        if (cand.isEmpty()) return null
        return IceCandidate(b.optString("mid", "0"), b.optInt("mline", 0), cand)
    }
}

// Outgoing messages of one side: counter and signer.
private class Outbox(val signer: MessageSigner, val from: String, val to: String, val sid: String) {
    private var n = 0L
    fun build(type: String, body: JSONObject): JSONObject = SignedMessages.build(signer, from, to, sid, ++n, type, body)
}

// Viewer side: wakes the owner and receives the payload. run() blocks and
// returns the result line of Section 13.
class ConnectSession(
    private val app: PvApp,
    private val peer: PeerProfile,
    private val forceRelay: Boolean,
    private val sizeBytes: Long,
    private val say: (String) -> Unit
) {
    private val t0 = System.currentTimeMillis()
    private fun ms(): Long = System.currentTimeMillis() - t0

    fun run(): String {
        val sid = Sessions.newSid()
        val session = app.accounts.session ?: return result(sid, outcome = "signed_out")
        val own = session.userId
        val topic = Topics.pair(own, peer.userId)
        val events = EventQueue()
        var wakeMs = -1L; var serviceMs = -1L; var channelMs = -1L; var payloadMs = -1L
        var sign = "none"; var turn = "none"; var path = "none"; var size = 0L
        var channel: SignalingChannel? = null
        var peerConn: PeerSession? = null
        var rejoined = false
        var channelOpen = false
        var lastIce = ""
        val signer = IdentitySigner(app.identityKeys)
        val outbox = Outbox(signer, own, peer.userId, sid)
        val verifier = MessageVerifier(own, peer.userId, sid, peer.identityPublicKey)

        fun finish(outcome: String): String {
            try {
                if (channelOpen) channel?.send(outbox.build("bye", JSONObject()))
            } catch (e: Exception) {
            }
            peerConn?.let { if (path == "none" && channelMs >= 0) path = it.path() }
            try { channel?.leave() } catch (e: Exception) {}
            try { peerConn?.close() } catch (e: Exception) {}
            return result(sid, wakeMs, serviceMs, sign, channelMs, payloadMs, size, path, turn, outcome)
        }

        // TURN credentials first: they are needed before the offer.
        val servers = try {
            app.accounts.withSession { app.accountService.turnCredentials(it) }.also { turn = if (it.any { s -> s.urls.any { u -> u.startsWith("turn") } }) "ok" else "none" }
        } catch (e: AccountException) {
            say("connect: turn credentials ${e.kind}")
            emptyList()
        }
        if (forceRelay && turn == "none") return finish("no_turn")

        // The join carries the access token: refresh it first when it is near expiry.
        channel = try {
            app.accounts.withSession { app.signaling.join(it, topic, events) }
        } catch (e: SignalingException) {
            say("connect: join ${e.kind}")
            return finish(when (e.kind) { SignalingException.Kind.NotAllowed -> "not_allowed"; SignalingException.Kind.Unauthorized -> "unauthorized"; else -> "offline" })
        } catch (e: AccountException) {
            say("connect: join ${e.kind}")
            return finish("unauthorized")
        }
        say("connect: joined at ${ms()} ms")

        val wake = try {
            app.accounts.withSession { app.accountService.wake(it, peer.userId, sid) }
        } catch (e: AccountException) {
            say("connect: wake ${e.kind}")
            return finish("wake_failed")
        }
        if (wake.outcome != WakeOutcome.Sent) {
            say("connect: wake ${wake.outcome} (${wake.status}${if (wake.detail > 0) ", fcm ${wake.detail}" else ""}${if (wake.reason.isNotEmpty()) ": ${wake.reason}" else ""})")
            return finish(when (wake.outcome) {
                WakeOutcome.NoDevice -> "no_device"; WakeOutcome.StaleDevice -> "stale_device"
                WakeOutcome.RateLimited -> "rate_limited"; WakeOutcome.NotConfigured -> "wake_not_configured"; else -> "wake_failed"
            })
        }
        wakeMs = ms()
        say("connect: wake sent at $wakeMs ms")

        // Phase 1: the owner's ready (or its status).
        var deadline = System.currentTimeMillis() + Sessions.READY_WAIT_MS
        var ready = false
        while (!ready) {
            val ev = events.poll(deadline) ?: return finish("unreachable")
            when (ev) {
                is Ev.Closed -> {
                    if (rejoined) return finish("offline")
                    rejoined = true
                    channel = try { app.accounts.withSession { app.signaling.join(it, topic, events) } } catch (e: Exception) { return finish("offline") }
                    say("signaling: rejoined after ${ms()} ms")
                }
                is Ev.Msg -> when (val v = verifier.check(ev.m)) {
                    is Verdict.Status -> { serviceMs = ms(); sign = v.reason; say("connect: owner status ${v.reason}"); return finish(v.reason) }
                    is Verdict.Ignored -> say("connect: ignored (${v.reason})")
                    is Verdict.Rejected -> { serviceMs = ms(); sign = v.reason.replace(' ', '_'); say("connect: rejected (${v.reason})"); return finish(sign) }
                    is Verdict.Accepted -> when (v.type) {
                        "ready" -> { serviceMs = ms(); sign = "ok"; ready = true; say("connect: owner ready at $serviceMs ms") }
                        "status" -> { serviceMs = ms(); sign = v.body.optString("reason", "status").take(32); return finish(sign) }
                        else -> say("connect: unexpected ${v.type} before ready")
                    }
                }
                else -> {}
            }
        }

        // Phase 2: offer, answer, candidates, channel open.
        val pcs = PeerSession(app, servers, forceRelay, events, say)
        peerConn = pcs
        pcs.offer()
        deadline = System.currentTimeMillis() + Sessions.CHANNEL_WAIT_MS
        var answered = false
        var expectedHash = ""
        while (!channelOpen) {
            val ev = events.poll(deadline) ?: return finish(if (answered) "connect_failed${if (lastIce.isNotEmpty()) "_$lastIce" else ""}" else "no_answer")
            when (ev) {
                is Ev.LocalSdp -> if (!channel!!.send(outbox.build("offer", JSONObject().put("sdp", ev.sdp.description).put("size", sizeBytes)))) say("connect: offer not accepted by the server")
                is Ev.LocalCand -> channel!!.send(outbox.build("ice", Sessions.candidateBody(ev.c)))
                is Ev.Closed -> {
                    if (rejoined) return finish("offline")
                    rejoined = true
                    channel = try { app.accounts.withSession { app.signaling.join(it, topic, events) } } catch (e: Exception) { return finish("offline") }
                    say("signaling: rejoined after ${ms()} ms")
                }
                is Ev.Msg -> when (val v = verifier.check(ev.m)) {
                    is Verdict.Status -> return finish(v.reason)
                    is Verdict.Ignored -> {}
                    is Verdict.Rejected -> { say("connect: rejected (${v.reason})"); return finish(v.reason.replace(' ', '_')) }
                    is Verdict.Accepted -> when (v.type) {
                        "answer" -> {
                            size = v.body.optLong("size", -1)
                            expectedHash = v.body.optString("sha256", "")
                            if (size < 0 || expectedHash.length != 64) return finish("bad_answer")
                            pcs.expect(size)
                            pcs.acceptAnswer(v.body.optString("sdp", ""))
                            answered = true
                            deadline = System.currentTimeMillis() + Sessions.CHANNEL_WAIT_MS
                            say("connect: answer at ${ms()} ms, payload $size bytes")
                        }
                        "ice" -> Sessions.candidateOf(v.body)?.let { pcs.addRemoteCandidate(it) }
                        "bye" -> return finish("owner_bye")
                        "status" -> return finish(v.body.optString("reason", "status").take(32))
                        else -> {}
                    }
                }
                is Ev.ChannelOpen -> { channelOpen = true; channelMs = ms(); say("connect: channel open at $channelMs ms") }
                is Ev.IceFailed -> { lastIce = "ice_failed"; return finish("connect_failed_ice_failed") }
                is Ev.ChannelClosed -> return finish("channel_closed")
                is Ev.PayloadDone -> {}
                is Ev.Cancelled -> return finish("cancelled")
            }
        }

        // Phase 3: the payload.
        deadline = System.currentTimeMillis() + Sessions.PAYLOAD_WAIT_MS
        while (true) {
            val ev = events.poll(deadline) ?: return finish("payload_timeout_${pcs.bytesReceived}")
            when (ev) {
                is Ev.PayloadDone -> {
                    if (ev.size != size || !ev.hash.equals(expectedHash, ignoreCase = true)) return finish("hash_mismatch")
                    payloadMs = ms()
                    say("connect: payload verified at $payloadMs ms, first byte ${if (pcs.firstByteAtMs > 0) pcs.firstByteAtMs - t0 else -1} ms")
                    path = pcs.path()
                    return finish("ok")
                }
                is Ev.LocalCand -> channel?.send(outbox.build("ice", Sessions.candidateBody(ev.c)))
                is Ev.Msg -> when (val v = verifier.check(ev.m)) {
                    is Verdict.Accepted -> if (v.type == "ice") Sessions.candidateOf(v.body)?.let { pcs.addRemoteCandidate(it) }
                    is Verdict.Rejected -> { say("connect: rejected (${v.reason})"); return finish(v.reason.replace(' ', '_')) }
                    else -> {}
                }
                is Ev.Closed -> say("signaling: lost after open")
                is Ev.ChannelClosed -> return finish("channel_closed_${pcs.bytesReceived}")
                is Ev.IceFailed -> return finish("ice_failed_${pcs.bytesReceived}")
                else -> {}
            }
        }
    }

    private fun result(sid: String, wake: Long = -1, service: Long = -1, sign: String = "none", channel: Long = -1, payload: Long = -1,
                       size: Long = 0, path: String = "none", turn: String = "none", outcome: String): String {
        fun t(v: Long) = if (v >= 0) v.toString() else "none"
        return "connect: result sid=${sid.take(8)} wake=${t(wake)} service=${t(service)} sign=$sign channel=${t(channel)} payload=${t(payload)} size=$size path=$path turn=$turn outcome=$outcome"
    }
}

// What the owner's side knew about the wake, for its log line.
class WakeInfo(val from: String, val sid: String, val receivedAtMs: Long, val priority: Int, val originalPriority: Int, val ageMs: Long) {
    var fgs: String = "unknown"
    var fgsAfterMs: Long = -1
}

// Owner side: answers one wake. run() blocks and returns the outcome word;
// the log line and the serve_log record are written here.
class ServeSession(private val app: PvApp, private val info: WakeInfo, private val signer: MessageSigner?, private val say: (String) -> Unit) {
    private val t0 = System.currentTimeMillis()
    private fun ms(): Long = System.currentTimeMillis() - t0
    private val events = EventQueue()

    // Signed by the identity key and the vault locks: the session ends.
    val signedByIdentity: Boolean get() = signer != null && signer.cert == null
    fun cancel() = events.cancel()

    fun run(): String {
        val session = app.accounts.session ?: return record("signed_out", "none")
        val own = session.userId
        val topic = Topics.pair(own, info.from)
        var channel: SignalingChannel? = null
        var peerConn: PeerSession? = null
        var rejoined = false
        var channelOpen = false
        val signWord = if (signer == null) "none" else if (signer.cert == null) "identity" else "serving"

        fun finish(outcome: String): String {
            val path = peerConn?.let { if (channelOpen) it.path() else null }
            try { channel?.leave() } catch (e: Exception) {}
            try { peerConn?.close() } catch (e: Exception) {}
            return record(outcome, signWord, path)
        }

        val peerKey = try {
            app.accounts.withSession { app.accountService.profileById(it, info.from) }?.identityPublicKey
        } catch (e: AccountException) {
            say("serve: lookup ${e.kind}")
            return finish("lookup_failed")
        }
        channel = try {
            app.accounts.withSession { app.signaling.join(it, topic, events) }
        } catch (e: SignalingException) {
            say("serve: join ${e.kind}")
            return finish("join_${e.kind.name.lowercase()}")
        } catch (e: AccountException) {
            say("serve: join ${e.kind}")
            return finish("join_unauthorized")
        }
        say("serve: joined at ${ms()} ms")
        if (signer == null) {
            // The vault is locked and no serving key exists: the one unsigned message.
            val status = JSONObject().put("v", SignedMessages.VERSION).put("from", own).put("to", info.from).put("sid", info.sid)
                .put("type", "status").put("body", JSONObject().put("reason", "owner_locked").toString())
            channel.send(status)
            say("serve: owner locked, status sent at ${ms()} ms")
            return finish("owner_locked")
        }
        if (peerKey == null) {
            say("serve: peer has no key")
            return finish("peer_no_key")
        }
        val outbox = Outbox(signer, own, info.from, info.sid)
        val verifier = MessageVerifier(own, info.from, info.sid, peerKey)
        val servers = try {
            app.accounts.withSession { app.accountService.turnCredentials(it) }
        } catch (e: AccountException) {
            say("serve: turn credentials ${e.kind}")
            emptyList()
        }
        if (!channel.send(outbox.build("ready", JSONObject()))) say("serve: ready not accepted by the server")
        say("serve: ready sent at ${ms()} ms")

        // The offer.
        var deadline = System.currentTimeMillis() + Sessions.READY_WAIT_MS
        var payload: ByteArray? = null
        var pcs: PeerSession? = null
        while (pcs == null) {
            val ev = events.poll(deadline) ?: return finish("no_offer")
            if (ev is Ev.Cancelled) return finish("vault_locked")
            when (ev) {
                is Ev.Closed -> {
                    if (rejoined) return finish("offline")
                    rejoined = true
                    channel = try { app.accounts.withSession { app.signaling.join(it, topic, events) } } catch (e: Exception) { return finish("offline") }
                    say("signaling: rejoined after ${ms()} ms")
                }
                is Ev.Msg -> when (val v = verifier.check(ev.m)) {
                    is Verdict.Ignored -> say("serve: ignored (${v.reason})")
                    is Verdict.Rejected -> { say("serve: rejected (${v.reason})"); return finish("bad_" + v.reason.replace(' ', '_')) }
                    is Verdict.Status -> {}
                    is Verdict.Accepted -> when (v.type) {
                        "offer" -> {
                            val want = v.body.optLong("size", Sessions.DEFAULT_PAYLOAD).coerceIn(1L, Sessions.MAX_PAYLOAD)
                            val bytes = ByteArray(want.toInt())
                            SecureRandom().nextBytes(bytes)
                            payload = bytes
                            val p = PeerSession(app, servers, false, events, say)
                            peerConn = p
                            pcs = p
                            p.answer(v.body.optString("sdp", ""))
                            say("serve: offer at ${ms()} ms, payload $want bytes")
                        }
                        "bye" -> return finish("viewer_bye")
                        else -> say("serve: unexpected ${v.type} before the offer")
                    }
                }
                else -> {}
            }
        }
        val p: PeerSession = pcs
        val bytes = payload!!
        val hash = Sessions.sha256Hex(bytes)

        // Answer, candidates, channel open.
        deadline = System.currentTimeMillis() + Sessions.CHANNEL_WAIT_MS
        while (!channelOpen) {
            val ev = events.poll(deadline) ?: return finish("channel_timeout")
            if (ev is Ev.Cancelled) return finish("vault_locked")
            when (ev) {
                is Ev.LocalSdp -> if (!channel!!.send(outbox.build("answer", JSONObject().put("sdp", ev.sdp.description).put("size", bytes.size).put("sha256", hash)))) say("serve: answer not accepted by the server")
                is Ev.LocalCand -> channel!!.send(outbox.build("ice", Sessions.candidateBody(ev.c)))
                is Ev.Closed -> {
                    if (rejoined) return finish("offline")
                    rejoined = true
                    channel = try { app.accounts.withSession { app.signaling.join(it, topic, events) } } catch (e: Exception) { return finish("offline") }
                    say("signaling: rejoined after ${ms()} ms")
                }
                is Ev.Msg -> when (val v = verifier.check(ev.m)) {
                    is Verdict.Accepted -> when (v.type) {
                        "ice" -> Sessions.candidateOf(v.body)?.let { p.addRemoteCandidate(it) }
                        "bye" -> return finish("viewer_bye")
                        else -> {}
                    }
                    is Verdict.Rejected -> { say("serve: rejected (${v.reason})"); return finish("bad_" + v.reason.replace(' ', '_')) }
                    else -> {}
                }
                is Ev.ChannelOpen -> { channelOpen = true; say("serve: channel open at ${ms()} ms") }
                is Ev.IceFailed -> return finish("ice_failed")
                is Ev.ChannelClosed -> return finish("channel_closed")
                else -> {}
            }
        }

        // The payload, then wait for the viewer's bye.
        val stalls = p.send(bytes)
        if (stalls < 0) return finish("send_failed")
        val drained = p.drain(Sessions.SERVE_IDLE_MS)
        say("serve: ${bytes.size} bytes queued at ${ms()} ms, $stalls stalls, drained $drained")
        deadline = System.currentTimeMillis() + Sessions.SERVE_IDLE_MS
        while (true) {
            val ev = events.poll(deadline) ?: return finish(if (drained) "ok_no_bye" else "bye_timeout")
            if (ev is Ev.Cancelled) return finish("vault_locked")
            when (ev) {
                is Ev.Msg -> when (val v = verifier.check(ev.m)) {
                    is Verdict.Accepted -> when (v.type) {
                        "bye" -> return finish("ok")
                        "ice" -> Sessions.candidateOf(v.body)?.let { p.addRemoteCandidate(it) }
                        else -> {}
                    }
                    is Verdict.Rejected -> return finish("bad_" + v.reason.replace(' ', '_'))
                    else -> {}
                }
                is Ev.LocalCand -> channel?.send(outbox.build("ice", Sessions.candidateBody(ev.c)))
                is Ev.Closed -> say("signaling: lost after open")
                is Ev.ChannelClosed -> return finish(if (drained) "ok_channel_closed" else "channel_closed")
                is Ev.IceFailed -> return finish(if (drained) "ok_ice_failed" else "ice_failed")
                else -> {}
            }
        }
    }

    // The owner's result line (Section 13): logcat always, serve_log.txt in
    // the debug build. Nothing but timings, words and the sid prefix.
    private fun record(outcome: String, sign: String, path: String? = null): String {
        val line = "serve: sid=${info.sid.take(8)} prio=${info.priority}/${info.originalPriority} age=${info.ageMs} fgs=${info.fgs} after=${info.fgsAfterMs} sign=$sign outcome=$outcome ${ms()}" +
            (path?.let { " path=$it" } ?: "")
        say(line)
        ServeLog.append(app, line)
        return outcome
    }
}

// files/debug/serve_log.txt: one line per wake, read by serve_status after
// the process was killed. Debug build only.
object ServeLog {
    private const val MAX_BYTES = 256 * 1024

    fun file(context: Context): File = File(File(context.filesDir, "debug"), "serve_log.txt")

    @Synchronized
    fun append(context: Context, line: String) {
        if (!BuildConfig.DEBUG) return
        try {
            val f = file(context)
            f.parentFile?.mkdirs()
            if (f.length() > MAX_BYTES) f.delete()
            f.appendText(line + "\n")
        } catch (e: java.io.IOException) {
            Log.i(Sessions.TAG, "serve log: write failed")
        }
    }

    fun read(context: Context): List<String> = try {
        val f = file(context)
        if (f.isFile) f.readLines() else emptyList()
    } catch (e: java.io.IOException) {
        emptyList()
    }

    fun clear(context: Context) {
        file(context).delete()
    }
}
