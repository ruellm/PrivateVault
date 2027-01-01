package com.privatevault.app

import android.util.Base64
import org.json.JSONException
import org.json.JSONObject

// Signed signaling messages (Stage 5B, docs/PHASE5B_DESIGN.md Section 6) and
// the session key certificate of Stage 5C1 (docs/PHASE5C1_DESIGN.md Section
// 8.4, pv-cert-2). Signing is Ed25519 through the core; nothing here logs
// message content.

// Something that signs with a 32-byte Ed25519 public key behind it: the
// identity key while the vault is open, or a session key certified for one
// request.
interface MessageSigner {
    val publicKey: ByteArray
    fun sign(message: ByteArray): ByteArray
    // The certificate carried with every message, or null for the identity key.
    val cert: JSONObject?
}

class IdentitySigner(private val keys: IdentityKeys) : MessageSigner {
    override val publicKey: ByteArray get() = keys.ensure()
    override fun sign(message: ByteArray): ByteArray = keys.sign(message)
    override val cert: JSONObject? get() = null
}

object SignedMessages {
    const val VERSION = 1
    const val CLOCK_SKEW_MS = 60_000L
    private const val PREFIX = "pv-sig-1\n"
    private const val CERT_PREFIX = "pv-cert-2\n"
    private const val REQUEST_PREFIX = "pv-req-1\n"

    val TYPES = setOf("ready", "offer", "answer", "ice", "bye", "status")

    fun bytesToSign(v: Int, from: String, to: String, sid: String, n: Long, ts: Long, type: String, body: String): ByteArray =
        (PREFIX + v + "\n" + from + "\n" + to + "\n" + sid + "\n" + n + "\n" + ts + "\n" + type + "\n" + body).toByteArray(Charsets.UTF_8)

    fun build(signer: MessageSigner, from: String, to: String, sid: String, n: Long, type: String, body: JSONObject, ts: Long = System.currentTimeMillis()): JSONObject {
        val bodyText = body.toString()
        val sig = signer.sign(bytesToSign(VERSION, from, to, sid, n, ts, type, bodyText))
        val m = JSONObject()
            .put("v", VERSION).put("from", from).put("to", to).put("sid", sid).put("n", n).put("ts", ts)
            .put("type", type).put("body", bodyText)
            .put("sig", Base64.encodeToString(sig, Base64.NO_WRAP))
        signer.cert?.let { m.put("cert", it) }
        return m
    }

    // pv-cert-2: the identity key vouches for a session key for one request.
    fun certBytes(owner: String, pub: ByteArray, issued: Long, expires: Long, request: String): ByteArray =
        (CERT_PREFIX + owner + "\n" + Base64.encodeToString(pub, Base64.NO_WRAP) + "\n" + issued + "\n" + expires + "\n" + request).toByteArray(Charsets.UTF_8)

    fun buildCert(identity: MessageSigner, owner: String, pub: ByteArray, issued: Long, expires: Long, request: String): JSONObject {
        val sig = identity.sign(certBytes(owner, pub, issued, expires, request))
        return JSONObject().put("owner", owner).put("pub", Base64.encodeToString(pub, Base64.NO_WRAP))
            .put("issued", issued).put("expires", expires).put("req", request).put("sig", Base64.encodeToString(sig, Base64.NO_WRAP))
    }

    // The key a certificate vouches for, when the certificate is valid for the
    // owner and this request under the owner's profile key at the given time;
    // null otherwise.
    fun certKey(cert: JSONObject, owner: String, ownerKey: ByteArray, nowMs: Long, request: String): ByteArray? {
        return try {
            if (cert.getString("owner") != owner) return null
            if (cert.getString("req") != request) return null
            val pub = Base64.decode(cert.getString("pub"), Base64.DEFAULT)
            if (pub.size != NativeBridge.IDENTITY_PUBLIC_BYTES) return null
            val issued = cert.getLong("issued")
            val expires = cert.getLong("expires")
            if (issued > nowMs + CLOCK_SKEW_MS || expires <= nowMs) return null
            val sig = Base64.decode(cert.getString("sig"), Base64.DEFAULT)
            if (sig.size != NativeBridge.IDENTITY_SIGNATURE_BYTES) return null
            if (!IdentityKeys.verify(ownerKey, certBytes(owner, pub, issued, expires, request), sig)) return null
            pub
        } catch (e: JSONException) {
            null
        } catch (e: IllegalArgumentException) {
            null
        }
    }

    // pv-req-1 (docs/PHASE5C1_DESIGN.md Section 6.2): what the recipient's
    // identity key signs when it asks to view.
    fun requestBytes(share: String, requester: String, sid: String, ts: Long): ByteArray =
        (REQUEST_PREFIX + share + "\n" + requester + "\n" + sid + "\n" + ts).toByteArray(Charsets.UTF_8)

    fun signRequest(signer: MessageSigner, share: String, requester: String, sid: String, ts: Long): String =
        Base64.encodeToString(signer.sign(requestBytes(share, requester, sid, ts)), Base64.NO_WRAP)

    fun verifyRequest(key: ByteArray, share: String, requester: String, sid: String, ts: Long, sigBase64: String): Boolean {
        val sig = try { Base64.decode(sigBase64, Base64.DEFAULT) } catch (e: IllegalArgumentException) { return false }
        if (sig.size != NativeBridge.IDENTITY_SIGNATURE_BYTES) return false
        return IdentityKeys.verify(key, requestBytes(share, requester, sid, ts), sig)
    }
}

// What the receiver decided about one message.
sealed class Verdict {
    // Accepted: the type and the parsed body.
    class Accepted(val type: String, val body: JSONObject, val n: Long) : Verdict()
    // Dropped, session goes on (another session on the topic, a stale candidate).
    class Ignored(val reason: String) : Verdict()
    // Dropped, session ends.
    class Rejected(val reason: String) : Verdict()
    // The unsigned status exception: reported, never acted on.
    class Status(val reason: String) : Verdict()
}

// Checks every incoming message of one session against the peer's profile
// key: addressee, sender, session, time window, counter, signature, and the
// certificate when there is one, which must name this request. Not thread
// safe; the session serializes.
class MessageVerifier(private val ownId: String, private val peerId: String, private val sid: String, private val peerKey: ByteArray?, private val request: String = "") {
    var lastN = 0L
        private set
    private val seenOtherSids = HashSet<String>()

    fun check(m: JSONObject, nowMs: Long = System.currentTimeMillis()): Verdict {
        val type = m.optString("type", "")
        val from = m.optString("from", "")
        val to = m.optString("to", "")
        val msid = m.optString("sid", "")
        if (type == "status" && !m.has("sig")) {
            // Unsigned, carries a reason word only. Must still be for this session.
            if (from != peerId || to != ownId || msid != sid) return Verdict.Ignored("other session")
            val reason = try { JSONObject(m.optString("body", "{}")).optString("reason", "") } catch (e: JSONException) { "" }
            return Verdict.Status(reason.take(32))
        }
        if (msid != sid) {
            val first = seenOtherSids.add(msid)
            return Verdict.Ignored(if (first) "other session" else "other session again")
        }
        if (to != ownId) return Verdict.Rejected("wrong addressee")
        if (from != peerId) return Verdict.Rejected("wrong sender")
        if (type !in SignedMessages.TYPES) return Verdict.Rejected("unknown type")
        val v = m.optInt("v", 0)
        if (v != SignedMessages.VERSION) return Verdict.Rejected("version")
        val ts = m.optLong("ts", 0)
        if (Math.abs(ts - nowMs) > SignedMessages.CLOCK_SKEW_MS) return Verdict.Rejected("stale")
        val n = m.optLong("n", 0)
        if (n <= lastN) return if (type == "ice") Verdict.Ignored("stale candidate") else Verdict.Rejected("replayed")
        val bodyText = m.optString("body", "")
        val key = peerKey ?: return Verdict.Rejected("no key")
        val sig = try { Base64.decode(m.optString("sig", ""), Base64.DEFAULT) } catch (e: IllegalArgumentException) { return Verdict.Rejected("bad signature") }
        if (sig.size != NativeBridge.IDENTITY_SIGNATURE_BYTES) return Verdict.Rejected("bad signature")
        val signingKey = if (m.has("cert")) {
            SignedMessages.certKey(m.getJSONObject("cert"), peerId, key, nowMs, request) ?: return Verdict.Rejected("bad certificate")
        } else key
        if (!IdentityKeys.verify(signingKey, SignedMessages.bytesToSign(v, from, to, msid, n, ts, type, bodyText), sig)) {
            return Verdict.Rejected("bad signature")
        }
        val body = try { JSONObject(bodyText) } catch (e: JSONException) { return Verdict.Rejected("malformed body") }
        lastN = n
        return Verdict.Accepted(type, body, n)
    }
}
