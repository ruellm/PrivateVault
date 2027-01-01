package com.privatevault.app

import android.content.Context
import android.util.Log
import org.json.JSONException
import org.json.JSONObject
import org.webrtc.IceCandidate
import org.webrtc.SessionDescription
import java.io.File
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

// The two sides of one approved view (Stage 5C1, docs/PHASE5C1_DESIGN.md
// Sections 7, 8.5 and 10), over the 5B signaling and channel. Every callback
// from the socket and from WebRTC becomes an event on one queue, drained by
// the thread that runs the session, so the verifier and the peer connection
// are touched from one thread. Result lines carry timings, reason words,
// candidate types and id prefixes.

private sealed class Ev {
    class Msg(val m: JSONObject) : Ev()
    class Closed(val reason: String) : Ev()
    class LocalSdp(val sdp: SessionDescription) : Ev()
    class LocalCand(val c: IceCandidate) : Ev()
    object ChannelOpen : Ev()
    object ChannelClosed : Ev()
    object IceFailed : Ev()
    class IceDisconnected(val disconnected: Boolean) : Ev()
    class PayloadDone(val size: Long, val hash: String) : Ev()
    class Control(val text: String) : Ev()
    // The owner was told to stop: stopped, revoked.
    class Cancelled(val reason: String) : Ev()
    // A retry push with a new signaling session.
    class Retry(val sid: String) : Ev()
    // The recipient's screen sends opened or closed.
    class Send(val text: String) : Ev()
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
    override fun onIceDisconnected(disconnected: Boolean) { q.add(Ev.IceDisconnected(disconnected)) }
    override fun onPayloadComplete(size: Long, sha256Hex: String) { q.add(Ev.PayloadDone(size, sha256Hex)) }
    override fun onControl(text: String) { q.add(Ev.Control(text)) }

    fun poll(deadlineMs: Long): Ev? {
        val wait = deadlineMs - System.currentTimeMillis()
        if (wait <= 0) return null
        return q.poll(wait, TimeUnit.MILLISECONDS)
    }
}

object Sessions {
    const val TAG = "PrivateVault"
    const val READY_REPEAT_MS = 2_000L
    const val READY_WAIT_MS = 30_000L
    const val CHANNEL_WAIT_MS = 20_000L
    const val OPEN_WAIT_MS = 30_000L
    const val PAYLOAD_WAIT_MS = 120_000L
    const val VIEW_LIMIT_MS = 5L * 60L * 1000L
    const val RETRY_WINDOW_MS = 2L * 60L * 1000L
    const val SESSION_LIFE_MS = 10L * 60L * 1000L
    const val LOSS_GRACE_MS = 15_000L
    const val POLL_MS = 5_000L
    const val REPUSH_AT_MS = 12_000L
    const val MAX_REJOINS = 3

    fun newSid(): String = ByteArray(16).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }

    fun sha256Hex(b: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }

    fun candidateBody(c: IceCandidate): JSONObject = JSONObject().put("mid", c.sdpMid).put("mline", c.sdpMLineIndex).put("cand", c.sdp)

    fun candidateOf(b: JSONObject): IceCandidate? {
        val cand = b.optString("cand", "")
        if (cand.isEmpty()) return null
        return IceCandidate(b.optString("mid", "0"), b.optInt("mline", 0), cand)
    }

    // The control messages of Section 7.3.
    fun control(t: String, reason: String? = null): String {
        val o = JSONObject().put("t", t)
        if (reason != null) o.put("reason", reason)
        return o.toString()
    }

    fun controlType(text: String): Pair<String, String> = try {
        val o = JSONObject(text)
        o.optString("t", "") to o.optString("reason", "")
    } catch (e: JSONException) {
        "" to ""
    }
}

// Outgoing messages of one side: counter and signer.
private class Outbox(val signer: MessageSigner, val from: String, val to: String, val sid: String) {
    private var n = 0L
    fun build(type: String, body: JSONObject): JSONObject = SignedMessages.build(signer, from, to, sid, ++n, type, body)
}

// The live view sessions of the owner's process, by request id.
object ViewSessions {
    private val map = ConcurrentHashMap<String, ViewSession>()

    fun put(s: ViewSession) { map[s.requestId] = s }
    fun get(requestId: String): ViewSession? = map[requestId]
    fun remove(requestId: String) { map.remove(requestId) }
    fun all(): List<ViewSession> = map.values.toList()

    fun stopForShare(shareId: String, reason: String) {
        for (s in map.values) if (s.shareId == shareId) s.cancel(reason)
    }

    fun stopForUser(userId: String, reason: String) {
        for (s in map.values) if (s.requesterId == userId) s.cancel(reason)
    }

    // A lock before Allow wipes every prepared session (D-096).
    fun onVaultLocked() {
        for (s in map.values) if (s.state == ViewSession.State.PREPARED) s.wipeBeforeAllow("locked")
    }
}

// Owner side (Section 8.5): from the approval screen opening to the end of
// the view. prepare() and allow() run on the approval screen's worker;
// serve() blocks on the service thread and returns the outcome word.
class ViewSession(
    private val app: PvApp,
    val requestId: String,
    val shareId: String,
    val requesterId: String,
    private val requesterKey: ByteArray,
    val requesterHandle: String,
    @Volatile var sid: String,
    val objectHex: String,
    private val requestedAtMs: Long,
    // Start of the timings in the result line: the push arrival when known.
    startedAtMs: Long = System.currentTimeMillis()
) {
    enum class State { PREPARED, ALLOWED, SERVING, VIEWING, ENDED }

    interface Listener {
        // A short line for the approval screen.
        fun onViewState(text: String)
        fun onViewEnded(outcome: String)
    }

    companion object {
        const val TAG = "PrivateVault"
    }

    @Volatile var state = State.PREPARED
        private set
    @Volatile var listener: Listener? = null
    // Re-acquires the service wake lock for the view.
    @Volatile var wakeLockExtender: (() -> Unit)? = null
    private val events = EventQueue()
    private var prepared: ShareCopy.Prepared? = null
    private var signer: SessionSigner? = null
    private var copy: ByteArray? = null
    private var hash = ""
    private var allowedAtMs = 0L
    @Volatile private var openedOnce = false
    private var attempts = 0
    private val t0 = startedAtMs
    // Timings for the result line.
    private var receiptMs = -1L
    private var readyMs = -1L
    private var channelMs = -1L
    private var sentMs = -1L
    private var openedMs = -1L
    private var closedMs = -1L
    private var path = "none"

    val isPrepared: Boolean get() = state == State.PREPARED && prepared != null && signer != null
    val copySize: Int get() = copy?.size ?: 0
    val viewing: Boolean get() = state == State.VIEWING

    private fun say(line: String) = Log.i(TAG, line)

    // What needs the vault (D-096): the scaled bitmap and the certified key.
    // Returns a reason on failure; the session is then ended.
    fun prepare(vault: Vault): String? {
        if (state != State.PREPARED) return "state ${state.name.lowercase()}"
        val p = ShareCopy.prepare(vault, NativeBridge.fromHex(objectHex))
        if (p is ShareCopy.Prepare.Failed) {
            state = State.ENDED
            return p.reason
        }
        val ok = (p as ShareCopy.Prepare.Ok).prepared
        val s = try {
            SessionKeys.issue(app, requestId)
        } catch (e: Exception) {
            PhotoLoader.dispose(ok.bitmap)
            state = State.ENDED
            return "session key: ${e.javaClass.simpleName}"
        }
        synchronized(this) {
            if (state != State.PREPARED) {
                PhotoLoader.dispose(ok.bitmap)
                s.wipe()
                return "ended meanwhile"
            }
            prepared = ok
            signer = s
        }
        say("view: prepared ${requestId.take(8)} ${ok.bitmap.width}x${ok.bitmap.height} from ${ok.sourceWidth}x${ok.sourceHeight}")
        return null
    }

    // Deny, cancel, missed, a lock or the screen going before Allow.
    fun wipeBeforeAllow(reason: String) {
        synchronized(this) {
            if (state != State.PREPARED) return
            state = State.ENDED
            PhotoLoader.dispose(prepared?.bitmap)
            prepared = null
            signer?.wipe()
            signer = null
        }
        ViewSessions.remove(requestId)
        say("view: wiped ${requestId.take(8)} ($reason)")
    }

    // After Allow, with the server's view code: watermark, encode, hash. No
    // vault from here on.
    fun allow(viewCode: String): Boolean {
        val p: ShareCopy.Prepared
        synchronized(this) {
            if (state != State.PREPARED) return false
            p = prepared ?: return false
            prepared = null
            state = State.ALLOWED
        }
        val bytes = ShareCopy.finish(p, requesterHandle, viewCode)
        synchronized(this) {
            copy = bytes
            hash = Sessions.sha256Hex(bytes)
            allowedAtMs = System.currentTimeMillis()
        }
        say("view: allowed ${requestId.take(8)} copy ${bytes.size} bytes")
        return true
    }

    fun cancel(reason: String) {
        if (state == State.PREPARED) { wipeBeforeAllow(reason); return }
        events.q.add(Ev.Cancelled(reason))
    }

    // A view_retry push: the recipient asks again with a new sid.
    fun retry(newSid: String) {
        sid = newSid
        events.q.add(Ev.Retry(newSid))
    }

    fun noteReceiptAt(wallMs: Long) { if (receiptMs < 0 && wallMs >= 0) receiptMs = wallMs - t0 }

    // Whether a retry can still be served (D-084).
    fun retryable(): Boolean = state != State.ENDED && !openedOnce && copy != null &&
        System.currentTimeMillis() < allowedAtMs + Sessions.RETRY_WINDOW_MS + 30_000L

    // Runs rounds until the view ends or the session expires; one round per
    // sid. Returns the outcome word; the result line is recorded here.
    fun serve(): String {
        if (copy == null) return finish("not_allowed")
        var outcome: String
        while (true) {
            state = State.SERVING
            outcome = round()
            if (outcome != "retry") break
        }
        return finish(outcome)
    }

    private fun end(outcome: String) = outcome

    // One signaling session: join, ready until the offer, answer, channel,
    // bytes, opened, the view, closed.
    private fun round(): String {
        val session = app.accounts.session ?: return "signed_out"
        val own = session.userId
        val sid = this.sid
        val signer = this.signer ?: return "no_key"
        val bytes = copy ?: return "not_allowed"
        val topic = Topics.view(requestId)
        var channel: SignalingChannel? = null
        var peerConn: PeerSession? = null
        var rejoins = 0
        var channelOpen = false
        val outbox = Outbox(signer, own, requesterId, sid)
        val verifier = MessageVerifier(own, requesterId, sid, requesterKey, requestId)
        val roundStart = System.currentTimeMillis()
        fun ms(): Long = System.currentTimeMillis() - t0

        fun leave() {
            peerConn?.let { if (channelOpen) path = it.path() }
            try { channel?.leave() } catch (e: Exception) {}
            try { peerConn?.close() } catch (e: Exception) {}
        }
        // A failed round before opened: the session waits for a retry.
        fun failed(word: String): String {
            say("view: round ${word} at ${ms()} ms")
            leave()
            return if (retryable()) "retry_wait" else word
        }
        fun stop(reason: String): String {
            if (channelOpen) peerConn?.sendControl(Sessions.control("stop", reason))
            leave()
            return reason
        }
        fun rejoin(): Boolean {
            if (rejoins >= Sessions.MAX_REJOINS) return false
            rejoins++
            channel = try { app.accounts.withSession { app.signaling.join(it, topic, events) } } catch (e: Exception) { return false }
            say("signaling: rejoined after ${ms()} ms")
            return true
        }

        val servers = try {
            app.accounts.withSession { app.accountService.turnCredentials(it) }
        } catch (e: AccountException) {
            say("view: turn credentials ${e.kind}")
            emptyList()
        }
        channel = try {
            app.accounts.withSession { app.signaling.join(it, topic, events) }
        } catch (e: SignalingException) {
            say("view: join ${e.kind}")
            return failed("join_${e.kind.name.lowercase()}")
        } catch (e: AccountException) {
            say("view: join ${e.kind}")
            return failed("join_unauthorized")
        }
        say("view: joined at ${ms()} ms")

        // Ready every 2 s until the offer (D-097).
        val readyUntil = System.currentTimeMillis() + Sessions.READY_WAIT_MS
        var nextReady = 0L
        var pcs: PeerSession? = null
        while (pcs == null) {
            val now = System.currentTimeMillis()
            if (now >= readyUntil) return failed("no_offer")
            if (now >= nextReady) {
                if (!channel!!.send(outbox.build("ready", JSONObject()))) say("view: ready not accepted by the server")
                if (readyMs < 0) { readyMs = ms(); say("view: ready sent at $readyMs ms") }
                nextReady = now + Sessions.READY_REPEAT_MS
            }
            val ev = events.poll(minOf(nextReady, readyUntil)) ?: continue
            when (ev) {
                is Ev.Cancelled -> return stop(ev.reason)
                is Ev.Retry -> { leave(); return "retry" }
                is Ev.Closed -> if (!rejoin()) return failed("offline")
                is Ev.Msg -> when (val v = verifier.check(ev.m)) {
                    is Verdict.Ignored -> say("view: ignored (${v.reason})")
                    is Verdict.Rejected -> { say("view: rejected (${v.reason})"); return failed("bad_" + v.reason.replace(' ', '_')) }
                    is Verdict.Status -> {}
                    is Verdict.Accepted -> when (v.type) {
                        "offer" -> {
                            val p = PeerSession(app, servers, false, events) { say(it) }
                            peerConn = p
                            pcs = p
                            p.answer(v.body.optString("sdp", ""))
                            say("view: offer at ${ms()} ms")
                        }
                        "bye" -> return failed("recipient_bye")
                        "status" -> return failed(v.body.optString("reason", "status").take(32))
                        else -> say("view: unexpected ${v.type} before the offer")
                    }
                }
                else -> {}
            }
        }
        val p: PeerSession = pcs

        // Answer with size and hash, candidates, channel open.
        var deadline = System.currentTimeMillis() + Sessions.CHANNEL_WAIT_MS
        while (!channelOpen) {
            val ev = events.poll(deadline) ?: return failed("channel_timeout")
            when (ev) {
                is Ev.Cancelled -> return stop(ev.reason)
                is Ev.Retry -> { leave(); return "retry" }
                is Ev.LocalSdp -> if (!channel!!.send(outbox.build("answer", JSONObject().put("sdp", ev.sdp.description).put("size", bytes.size).put("sha256", hash)))) say("view: answer not accepted by the server")
                is Ev.LocalCand -> channel!!.send(outbox.build("ice", Sessions.candidateBody(ev.c)))
                is Ev.Closed -> if (!rejoin()) return failed("offline")
                is Ev.Msg -> when (val v = verifier.check(ev.m)) {
                    is Verdict.Accepted -> when (v.type) {
                        "ice" -> Sessions.candidateOf(v.body)?.let { p.addRemoteCandidate(it) }
                        "bye" -> return failed("recipient_bye")
                        "status" -> return failed(v.body.optString("reason", "status").take(32))
                        else -> {}
                    }
                    is Verdict.Rejected -> { say("view: rejected (${v.reason})"); return failed("bad_" + v.reason.replace(' ', '_')) }
                    else -> {}
                }
                is Ev.ChannelOpen -> { channelOpen = true; channelMs = ms(); say("view: channel open at $channelMs ms"); wakeLockExtender?.invoke() }
                is Ev.IceFailed -> return failed("ice_failed")
                is Ev.ChannelClosed -> return failed("channel_closed")
                else -> {}
            }
        }

        // The copy, then report_sent.
        attempts++
        val stalls = p.send(bytes)
        if (stalls < 0) return failed("send_failed")
        val drained = p.drain(Sessions.OPEN_WAIT_MS)
        sentMs = ms()
        say("view: ${bytes.size} bytes sent at $sentMs ms, $stalls stalls, drained $drained")
        report("sent") { app.accountService.reportSent(it, requestId) }
        listener?.onViewState("sent, waiting for the opening")

        // Opened within 30 s, then the view until closed, stop or the limit.
        deadline = System.currentTimeMillis() + Sessions.OPEN_WAIT_MS
        var viewUntil = 0L
        while (true) {
            val ev = events.poll(deadline) ?: return if (openedOnce) limitOrClose(p, channel) else failed("no_open")
            when (ev) {
                is Ev.Cancelled -> { val r = stop(ev.reason); if (openedOnce) closeReport(); return r }
                is Ev.Retry -> { if (openedOnce) { leave(); return "viewed" }; leave(); return "retry" }
                is Ev.Control -> {
                    val (t, _) = Sessions.controlType(ev.text)
                    when (t) {
                        "opened" -> if (!openedOnce) {
                            openedOnce = true
                            openedMs = ms()
                            state = State.VIEWING
                            say("view: opened at $openedMs ms")
                            report("opened") { app.accountService.reportOpened(it, requestId) }
                            listener?.onViewState("viewing now")
                            viewUntil = System.currentTimeMillis() + Sessions.VIEW_LIMIT_MS
                            deadline = viewUntil
                        }
                        "closed" -> { closedMs = ms(); leave(); if (openedOnce) closeReport(); return if (openedOnce) "viewed" else failed("closed_before_open") }
                        else -> say("view: control ${t.take(16)} ignored")
                    }
                }
                is Ev.Msg -> when (val v = verifier.check(ev.m)) {
                    is Verdict.Accepted -> when (v.type) {
                        "ice" -> Sessions.candidateOf(v.body)?.let { p.addRemoteCandidate(it) }
                        "bye" -> { closedMs = ms(); leave(); if (openedOnce) closeReport(); return if (openedOnce) "viewed" else failed("recipient_bye") }
                        "status" -> if (!openedOnce) return failed(v.body.optString("reason", "status").take(32))
                        else -> {}
                    }
                    is Verdict.Rejected -> { say("view: rejected (${v.reason})"); if (!openedOnce) return failed("bad_" + v.reason.replace(' ', '_')) }
                    else -> {}
                }
                is Ev.LocalCand -> channel?.send(outbox.build("ice", Sessions.candidateBody(ev.c)))
                is Ev.Closed -> say("signaling: lost after open")
                is Ev.ChannelClosed, is Ev.IceFailed -> { closedMs = ms(); leave(); if (openedOnce) closeReport(); return if (openedOnce) "viewed_lost" else failed("channel_closed") }
                else -> {}
            }
            if (openedOnce && System.currentTimeMillis() >= viewUntil) return limitOrClose(p, channel)
        }
    }

    private fun limitOrClose(p: PeerSession, channel: SignalingChannel?): String {
        say("view: 5 minute limit")
        p.sendControl(Sessions.control("stop", "limit"))
        closedMs = System.currentTimeMillis() - t0
        path = p.path()
        try { channel?.leave() } catch (e: Exception) {}
        try { p.close() } catch (e: Exception) {}
        closeReport()
        return "limit"
    }

    private fun closeReport() {
        if (closedMs < 0) closedMs = System.currentTimeMillis() - t0
        report("closed") { app.accountService.reportClosed(it, requestId, "viewed") }
    }

    private fun report(name: String, call: (Session) -> String) {
        try {
            val word = app.accounts.withSession(call)
            say("view: report_$name $word")
        } catch (e: Exception) {
            say("view: report_$name failed (${e.javaClass.simpleName})")
        }
    }

    // The end of the session: copy and key wiped, the result line written.
    private fun finish(outcome: String): String {
        synchronized(this) {
            state = State.ENDED
            copy?.fill(0)
            copy = null
            signer?.wipe()
            signer = null
            PhotoLoader.dispose(prepared?.bitmap)
            prepared = null
        }
        ViewSessions.remove(requestId)
        fun t(v: Long) = if (v >= 0) v.toString() else "none"
        val duration = if (openedMs >= 0 && closedMs >= 0) closedMs - openedMs else -1
        val line = "view: result req=${requestId.take(8)} sid=${sid.take(8)} receipt=${t(receiptMs)} ready=${t(readyMs)} channel=${t(channelMs)} sent=${t(sentMs)} opened=${t(openedMs)} duration=${t(duration)} attempts=$attempts path=$path outcome=$outcome"
        say(line)
        ViewLog.append(app, line)
        listener?.onViewEnded(outcome)
        return outcome
    }
}

// The one request session of the recipient's process (Section 10): from the
// tap on a share to the end of the view. Drives the waiting screen and the
// viewer through the listener, all on its own thread.
// The request session running now, for the inbox: a block of the owner
// cancels it. The viewer does not use it; it is bound to its own session.
object RequestSessions {
    @Volatile var current: RequestSession? = null
}

class RequestSession(
    private val app: PvApp,
    val share: SharedWithMe,
    private val listener: Listener,
    private val badSignature: Boolean = false
) {
    interface Listener {
        fun onRequestState(text: String)
        // The copy arrived and verified: the viewer takes the bytes.
        fun onCopy(copy: ByteArray)
        // Over without a view; message is what the screen says.
        fun onRequestFailed(word: String, message: String)
        // During the view: the owner stopped it or the channel was lost.
        fun onViewStopped(reason: String)
    }

    companion object {
        const val TAG = "PrivateVault"
    }

    private val events = EventQueue()
    @Volatile var requestId: String? = null
        private set
    @Volatile private var cancelled = false
    @Volatile private var viewing = false
    @Volatile private var opened = false
    private val t0 = System.currentTimeMillis()
    private fun ms(): Long = System.currentTimeMillis() - t0
    private fun say(line: String) = Log.i(TAG, line)
    private var thread: Thread? = null
    @Volatile var lastOutcome = ""
        private set

    // Set by the viewer showing this session's copy; called with the stop
    // reason when the owner stops the view or the channel is lost.
    @Volatile var viewerStop: ((String) -> Unit)? = null

    fun start() {
        RequestSessions.current = this
        thread = Thread({ run() }, "pv-request").also { it.start() }
    }

    // The user leaves the waiting screen: the request is cancelled.
    fun cancel() {
        cancelled = true
        events.q.add(Ev.Cancelled("cancelled"))
    }

    // The viewer shows the photo.
    fun opened() { events.q.add(Ev.Send("opened")) }

    // The viewer closed, for whatever reason.
    fun closed() { events.q.add(Ev.Send("closed")) }

    private fun run() {
        val outcome = try {
            runInner()
        } catch (e: Exception) {
            say("request: ${e.javaClass.simpleName}")
            listener.onRequestFailed("error", "Something went wrong")
            "error_${e.javaClass.simpleName}"
        }
        lastOutcome = outcome
        say("request: result req=${(requestId ?: "").take(8)} outcome=$outcome ${ms()} ms")
        if (RequestSessions.current === this) RequestSessions.current = null
    }

    private fun fail(word: String, message: String): String {
        listener.onRequestFailed(word, message)
        return word
    }

    private fun runInner(): String {
        val session = app.accounts.session ?: return fail("signed_out", "Signed out")
        val own = session.userId
        val ownerKey = share.ownerKey ?: return fail("no_key", "Not available")
        var sid = Sessions.newSid()
        val ts = System.currentTimeMillis()
        val signer: MessageSigner = if (badSignature) {
            // A signature under a key that is not this install's (T3 view_badsig).
            val pub = ByteArray(NativeBridge.IDENTITY_PUBLIC_BYTES)
            val out = LongArray(1)
            if (NativeBridge.nativeSessionKeypair(pub, out) != NativeBridge.OK) return fail("error", "Something went wrong")
            SessionSigner(out[0], pub, JSONObject())
        } else IdentitySigner(app.identityKeys)
        val sig = try {
            SignedMessages.signRequest(signer, share.shareId, own, sid, ts)
        } catch (e: IllegalStateException) {
            return fail("locked", "Vault locked")
        } finally {
            if (signer is SessionSigner) signer.wipe()
        }
        listener.onRequestState("asking")
        val r = try {
            app.accounts.withSession { app.accountService.viewRequest(it, share.shareId, sid, ts, sig) }
        } catch (e: AccountException) {
            return fail("offline", "Offline")
        }
        val id = r.requestId
        when {
            r.status == 429 -> return fail("too_soon", "Too soon, try again in ${r.retryAfterS} s")
            id == null -> return fail(r.error, if (r.error == "revoked" || r.error == "not_accepted" || r.error == "no_share") "Not available" else "Could not ask (${r.error})")
        }
        requestId = id
        say("request: ${id!!.take(8)} ${if (r.ok) "sent" else r.error} at ${ms()} ms")
        if (!r.ok) listener.onRequestState(if (r.error == "no_device") "The owner's phone is not reachable" else "waiting (${r.error})")
        else listener.onRequestState("Waiting for approval")

        val identity = IdentitySigner(app.identityKeys)
        val topic = Topics.view(id)
        var channel: SignalingChannel? = try {
            app.accounts.withSession { app.signaling.join(it, topic, events) }
        } catch (e: Exception) {
            say("request: join ${(e as? SignalingException)?.kind ?: e.javaClass.simpleName}")
            null
        }
        var rejoins = 0
        var outbox = Outbox(identity, own, share.ownerId, sid)
        var verifier = MessageVerifier(own, share.ownerId, sid, ownerKey, id)
        var pcs: PeerSession? = null
        var channelOpen = false
        var expectedHash = ""
        var size = -1L
        var copy: ByteArray? = null
        var repushed = false
        var allowedSeenAt = 0L
        var nextPoll = System.currentTimeMillis() + Sessions.POLL_MS
        var lossAt = 0L
        var attempts = 1

        fun leavePeer() {
            try { pcs?.close() } catch (e: Exception) {}
            pcs = null
            channelOpen = false
        }
        fun leaveAll() {
            leavePeer()
            try { channel?.leave() } catch (e: Exception) {}
            channel = null
        }
        fun rejoin(): Boolean {
            if (rejoins >= Sessions.MAX_REJOINS) return false
            rejoins++
            channel = try { app.accounts.withSession { app.signaling.join(it, topic, events) } } catch (e: Exception) { return false }
            say("signaling: rejoined after ${ms()} ms")
            return true
        }
        fun report(word: String) {
            try {
                val w = app.accounts.withSession { app.accountService.reportClosed(it, id, word) }
                say("request: report_closed $word -> $w")
            } catch (e: Exception) {
                say("request: report_closed failed (${e.javaClass.simpleName})")
            }
        }
        fun cancelOnServer() {
            try {
                val c = app.accounts.withSession { app.accountService.viewCancel(it, id) }
                say("request: cancel ${c.statusWord.ifEmpty { c.error }}")
            } catch (e: Exception) {
                say("request: cancel failed (${e.javaClass.simpleName})")
            }
        }
        // A failed delivery: retry within the window, else failed.
        fun retryOrFail(word: String): String? {
            say("request: delivery $word at ${ms()} ms")
            leavePeer()
            val newSid = Sessions.newSid()
            val rr = try {
                app.accounts.withSession { app.accountService.viewRetry(it, id, newSid) }
            } catch (e: AccountException) {
                null
            }
            if (rr == null || !rr.ok) {
                say("request: retry ${rr?.error ?: "offline"}")
                report("failed")
                leaveAll()
                return fail("failed", "The transfer failed")
            }
            attempts++
            sid = newSid
            outbox = Outbox(identity, own, share.ownerId, sid)
            verifier = MessageVerifier(own, share.ownerId, sid, ownerKey, id)
            expectedHash = ""
            size = -1
            allowedSeenAt = System.currentTimeMillis()
            listener.onRequestState("Trying again")
            return null
        }

        // TURN credentials before the offer.
        val servers = try {
            app.accounts.withSession { app.accountService.turnCredentials(it) }
        } catch (e: AccountException) {
            say("request: turn credentials ${e.kind}")
            emptyList()
        }

        while (true) {
            val now = System.currentTimeMillis()
            var deadline = nextPoll
            if (viewing && lossAt > 0) deadline = minOf(deadline, lossAt + Sessions.LOSS_GRACE_MS)
            val ev = events.poll(deadline)
            if (ev == null) {
                val t = System.currentTimeMillis()
                if (viewing && lossAt > 0 && t >= lossAt + Sessions.LOSS_GRACE_MS) {
                    say("request: channel lost for ${Sessions.LOSS_GRACE_MS} ms")
                    listener.onViewStopped("lost")
                    lossAt = 0
                    continue
                }
                if (t < nextPoll) continue
                nextPoll = t + Sessions.POLL_MS
                if (viewing) continue
                // The poll (step 3 of 4.2).
                val state = try {
                    app.accounts.withSession { app.accountService.requestState(it, id) }
                } catch (e: AccountException) {
                    say("request: poll ${e.kind}")
                    null
                } ?: continue
                when (state.outcome) {
                    "pending" -> {
                        if (!repushed && state.deliveredAt == null && ms() >= Sessions.REPUSH_AT_MS) {
                            repushed = true
                            val rp = try { app.accounts.withSession { app.accountService.viewRepush(it, id) } } catch (e: AccountException) { null }
                            say("request: repush ${rp?.let { if (it.ok) "sent" else it.error } ?: "offline"}")
                        }
                    }
                    "allowed" -> {
                        if (allowedSeenAt == 0L) allowedSeenAt = t
                        // Allowed but no channel after 45 s: a failed delivery.
                        if (!channelOpen && t - allowedSeenAt > 45_000L) retryOrFail("no_channel")?.let { return it }
                    }
                    "viewed" -> {}
                    "denied", "cancelled", "refused_revoked" -> { leaveAll(); return fail(state.outcome, "Not available") }
                    "missed" -> { leaveAll(); return fail("missed", "The owner did not answer") }
                    "failed" -> { leaveAll(); return fail("failed", "The transfer failed") }
                    else -> { leaveAll(); return fail(state.outcome, "Not available") }
                }
                continue
            }
            when (ev) {
                is Ev.Cancelled -> {
                    if (viewing) {
                        pcs?.sendControl(Sessions.control("closed"))
                        leaveAll()
                        report("viewed")
                        return "closed"
                    }
                    leaveAll()
                    if (copy == null) cancelOnServer()
                    return "cancelled"
                }
                is Ev.Send -> {
                    if (ev.text == "opened" && !opened) {
                        opened = true
                        viewing = true
                        pcs?.sendControl(Sessions.control("opened"))
                        try {
                            val w = app.accounts.withSession { app.accountService.reportOpened(it, id) }
                            say("request: report_opened $w")
                        } catch (e: Exception) {
                            say("request: report_opened failed (${e.javaClass.simpleName})")
                        }
                    } else if (ev.text == "closed") {
                        if (channelOpen) pcs?.sendControl(Sessions.control("closed"))
                        leaveAll()
                        report(if (opened) "viewed" else "failed")
                        return if (opened) "closed" else "closed_before_open"
                    }
                }
                is Ev.Closed -> {
                    if (viewing) { say("signaling: lost during the view") }
                    else if (!rejoin()) say("signaling: not rejoined, polling only")
                }
                is Ev.Msg -> when (val v = verifier.check(ev.m)) {
                    is Verdict.Ignored -> {}
                    is Verdict.Status -> say("request: owner status ${v.reason}")
                    is Verdict.Rejected -> say("request: rejected (${v.reason})")
                    is Verdict.Accepted -> when (v.type) {
                        "ready" -> if (pcs == null) {
                            say("request: owner ready at ${ms()} ms")
                            listener.onRequestState("Connecting")
                            val p = PeerSession(app, servers, false, events) { say(it) }
                            pcs = p
                            p.offer()
                        }
                        "answer" -> if (pcs != null && size < 0) {
                            size = v.body.optLong("size", -1)
                            expectedHash = v.body.optString("sha256", "")
                            if (size <= 0 || expectedHash.length != 64) { retryOrFail("bad_answer")?.let { return it }; continue }
                            pcs!!.expect(size, keep = true)
                            pcs!!.acceptAnswer(v.body.optString("sdp", ""))
                            say("request: answer at ${ms()} ms, copy $size bytes")
                        }
                        "ice" -> Sessions.candidateOf(v.body)?.let { pcs?.addRemoteCandidate(it) }
                        "bye" -> { leaveAll(); return fail("owner_bye", "Not available") }
                        else -> {}
                    }
                }
                is Ev.LocalSdp -> if (channel?.send(outbox.build("offer", JSONObject().put("sdp", ev.sdp.description))) != true) say("request: offer not accepted by the server")
                is Ev.LocalCand -> channel?.send(outbox.build("ice", Sessions.candidateBody(ev.c)))
                is Ev.ChannelOpen -> { channelOpen = true; say("request: channel open at ${ms()} ms"); listener.onRequestState("Receiving") }
                is Ev.PayloadDone -> {
                    if (ev.size != size || !ev.hash.equals(expectedHash, ignoreCase = true)) {
                        channel?.send(outbox.build("status", JSONObject().put("reason", "failed")))
                        retryOrFail("hash_mismatch")?.let { return it }
                        continue
                    }
                    say("request: copy verified at ${ms()} ms, attempts $attempts, path ${pcs?.path()}")
                    copy = pcs!!.takeReceived()
                    if (copy == null) { retryOrFail("no_copy")?.let { return it }; continue }
                    listener.onCopy(copy!!)
                }
                is Ev.Control -> {
                    val (t, reason) = Sessions.controlType(ev.text)
                    if (t == "stop") {
                        say("request: stop ${reason.take(16)}")
                        if (viewing) listener.onViewStopped(reason) else { leaveAll(); return fail("stopped", "Not available") }
                    }
                }
                is Ev.IceDisconnected -> if (viewing) lossAt = if (ev.disconnected) System.currentTimeMillis() else 0L
                is Ev.ChannelClosed, is Ev.IceFailed -> {
                    if (viewing) { say("request: channel closed during the view"); listener.onViewStopped("lost") }
                    else if (copy == null) retryOrFail("channel_closed")?.let { return it }
                }
                else -> {}
            }
        }
    }
}

// files/debug/view_log.txt: one line per view, read by view_log after the
// process was killed. Debug build only.
object ViewLog {
    private const val MAX_BYTES = 256 * 1024

    fun file(context: Context): File = File(File(context.filesDir, "debug"), "view_log.txt")

    @Synchronized
    fun append(context: Context, line: String) {
        if (!BuildConfig.DEBUG) return
        try {
            val f = file(context)
            f.parentFile?.mkdirs()
            if (f.length() > MAX_BYTES) f.delete()
            f.appendText(line + "\n")
        } catch (e: java.io.IOException) {
            Log.i(Sessions.TAG, "view log: write failed")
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
