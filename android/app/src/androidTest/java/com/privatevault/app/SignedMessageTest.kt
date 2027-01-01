package com.privatevault.app

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

// A signer over a fresh Ed25519 key pair made through the core, with no vault
// behind it: the session key path of Stage 5C1 (D-079). The secret lives in
// guarded native memory like the identity key.
class TestSigner(override val cert: JSONObject? = null) : MessageSigner {
    override val publicKey = ByteArray(NativeBridge.IDENTITY_PUBLIC_BYTES)
    private val handle: Long

    init {
        val out = LongArray(1)
        assertEquals(NativeBridge.OK, NativeBridge.nativeSessionKeypair(publicKey, out))
        handle = out[0]
    }

    override fun sign(message: ByteArray): ByteArray {
        val sig = ByteArray(NativeBridge.IDENTITY_SIGNATURE_BYTES)
        assertEquals(NativeBridge.OK, NativeBridge.nativeIdentitySign(handle, message, sig))
        return sig
    }

    fun free() = NativeBridge.nativeIdentityFree(handle)
}

// T2: signed signaling messages (docs/PHASE5B_DESIGN.md Section 6), the
// session key certificate pv-cert-2 and the request signature pv-req-1
// (docs/PHASE5C1_DESIGN.md Sections 8.4 and 6.2), checked with fresh keys
// and a fixed clock. Every refusal is matched on its reason word.
@RunWith(AndroidJUnit4::class)
class SignedMessageTest {
    private val viewer = "11111111-1111-4111-8111-111111111111"
    private val owner = "22222222-2222-4222-8222-222222222222"
    private val sid = "0123456789abcdef0123456789abcdef"
    private val now = 1_700_000_000_000L
    private val request = "33333333-3333-4333-8333-333333333333"
    private lateinit var ownerKey: TestSigner
    private lateinit var viewerKey: TestSigner
    private val freed = ArrayList<TestSigner>()

    @Before
    fun setUp() {
        assertEquals(NativeBridge.OK, NativeBridge.nativeInit())
        ownerKey = TestSigner()
        viewerKey = TestSigner()
        freed.add(ownerKey); freed.add(viewerKey)
    }

    @After
    fun tearDown() {
        for (s in freed) s.free()
    }

    // The viewer checks what the owner sent.
    private fun viewerSide() = MessageVerifier(viewer, owner, sid, ownerKey.publicKey, request)

    private fun fromOwner(signer: MessageSigner = ownerKey, n: Long = 1, type: String = "ready", to: String = viewer, from: String = owner,
                          msid: String = sid, ts: Long = now, body: JSONObject = JSONObject()) =
        SignedMessages.build(signer, from, to, msid, n, type, body, ts)

    private fun rejected(v: Verdict, reason: String) {
        assertTrue("expected rejected $reason, got ${describe(v)}", v is Verdict.Rejected && v.reason == reason)
    }

    private fun describe(v: Verdict) = when (v) {
        is Verdict.Accepted -> "accepted ${v.type}"
        is Verdict.Ignored -> "ignored ${v.reason}"
        is Verdict.Rejected -> "rejected ${v.reason}"
        is Verdict.Status -> "status ${v.reason}"
    }

    @Test
    fun signsAndVerifiesWithCounterAndBody() {
        val ver = viewerSide()
        val m = fromOwner(type = "answer", body = JSONObject().put("size", 7).put("sha256", "ab"))
        val v = ver.check(m, now)
        assertTrue(describe(v), v is Verdict.Accepted)
        v as Verdict.Accepted
        assertEquals("answer", v.type)
        assertEquals(7, v.body.getInt("size"))
        assertEquals(1L, ver.lastN)
        // The next counter value passes, the same one is a replay.
        assertTrue(ver.check(fromOwner(n = 2), now) is Verdict.Accepted)
        rejected(ver.check(fromOwner(n = 2), now), "replayed")
        rejected(ver.check(fromOwner(n = 1, type = "offer"), now), "replayed")
    }

    @Test
    fun staleCandidateIsDroppedWithoutEndingTheSession() {
        val ver = viewerSide()
        assertTrue(ver.check(fromOwner(n = 5), now) is Verdict.Accepted)
        val v = ver.check(fromOwner(n = 3, type = "ice", body = JSONObject().put("cand", "x")), now)
        assertTrue(describe(v), v is Verdict.Ignored && v.reason == "stale candidate")
        assertTrue(ver.check(fromOwner(n = 6), now) is Verdict.Accepted)
    }

    @Test
    fun flippedSignatureByteIsRefused() {
        val m = fromOwner()
        val sig = android.util.Base64.decode(m.getString("sig"), android.util.Base64.DEFAULT)
        sig[7] = (sig[7].toInt() xor 0x40).toByte()
        m.put("sig", android.util.Base64.encodeToString(sig, android.util.Base64.NO_WRAP))
        rejected(viewerSide().check(m, now), "bad signature")
    }

    @Test
    fun changedFieldAfterSigningIsRefused() {
        val m = fromOwner(type = "answer", body = JSONObject().put("size", 7))
        m.put("body", JSONObject().put("size", 8).toString())
        rejected(viewerSide().check(m, now), "bad signature")
    }

    @Test
    fun wrongAddresseeOrSenderEndsTheSession() {
        rejected(viewerSide().check(fromOwner(to = owner), now), "wrong addressee")
        val other = TestSigner().also { freed.add(it) }
        rejected(viewerSide().check(fromOwner(signer = other, from = "33333333-3333-4333-8333-333333333333"), now), "wrong sender")
        // The right sender id with another key.
        rejected(viewerSide().check(fromOwner(signer = other), now), "bad signature")
    }

    @Test
    fun oldTimestampIsStale() {
        rejected(viewerSide().check(fromOwner(ts = now - 61_000L), now), "stale")
        rejected(viewerSide().check(fromOwner(ts = now + 61_000L), now), "stale")
        assertTrue(viewerSide().check(fromOwner(ts = now - 59_000L), now) is Verdict.Accepted)
    }

    @Test
    fun otherSessionIsIgnoredNotRejected() {
        val ver = viewerSide()
        val v = ver.check(fromOwner(msid = "ffffffffffffffffffffffffffffffff"), now)
        assertTrue(describe(v), v is Verdict.Ignored && v.reason == "other session")
        assertTrue(ver.check(fromOwner(), now) is Verdict.Accepted)
    }

    @Test
    fun unknownTypeAndUnsignedStatus() {
        rejected(viewerSide().check(fromOwner(type = "hello"), now), "unknown type")
        val status = JSONObject().put("v", 1).put("from", owner).put("to", viewer).put("sid", sid).put("n", 1).put("ts", now)
            .put("type", "status").put("body", JSONObject().put("reason", "owner_locked").toString())
        val v = viewerSide().check(status, now)
        assertTrue(describe(v), v is Verdict.Status && v.reason == "owner_locked")
        // An unsigned status for another session is ignored, and an unsigned
        // ready is not a status.
        assertTrue(viewerSide().check(JSONObject(status.toString()).put("sid", "0".repeat(32)), now) is Verdict.Ignored)
        rejected(viewerSide().check(JSONObject(status.toString()).put("type", "ready"), now), "bad signature")
    }

    @Test
    fun noPeerKeyRefusesEverySignedMessage() {
        val ver = MessageVerifier(viewer, owner, sid, null, request)
        rejected(ver.check(fromOwner(), now), "no key")
    }

    @Test
    fun certifiedServingKeySignsForTheOwner() {
        val serving = TestSigner().also { freed.add(it) }
        val cert = SignedMessages.buildCert(ownerKey, owner, serving.publicKey, now - 1000, now + 3_600_000L, request)
        val certified = TestSigner(cert).also { freed.add(it) }
        // The certificate names the serving key, so the signer must be that key:
        // rebuild the message with the serving key and the certificate.
        val m = SignedMessages.build(object : MessageSigner {
            override val publicKey get() = serving.publicKey
            override fun sign(message: ByteArray) = serving.sign(message)
            override val cert get() = cert
        }, owner, viewer, sid, 1, "ready", JSONObject(), now)
        assertTrue(m.has("cert"))
        val v = viewerSide().check(m, now)
        assertTrue(describe(v), v is Verdict.Accepted)
        // Another key under a valid certificate for the serving key.
        val wrong = SignedMessages.build(certified, owner, viewer, sid, 1, "ready", JSONObject(), now)
        rejected(viewerSide().check(wrong, now), "bad signature")
    }

    @Test
    fun expiredOrForgedCertificateIsRefused() {
        val serving = TestSigner().also { freed.add(it) }
        val signer = { c: JSONObject -> object : MessageSigner {
            override val publicKey get() = serving.publicKey
            override fun sign(message: ByteArray) = serving.sign(message)
            override val cert get() = c
        } }
        val expired = SignedMessages.buildCert(ownerKey, owner, serving.publicKey, now - 7_200_000L, now - 1, request)
        rejected(viewerSide().check(SignedMessages.build(signer(expired), owner, viewer, sid, 1, "ready", JSONObject(), now), now), "bad certificate")
        assertNull(SignedMessages.certKey(expired, owner, ownerKey.publicKey, now, request))
        // Signed by a key that is not the owner's.
        val forged = SignedMessages.buildCert(viewerKey, owner, serving.publicKey, now - 1000, now + 3_600_000L, request)
        rejected(viewerSide().check(SignedMessages.build(signer(forged), owner, viewer, sid, 1, "ready", JSONObject(), now), now), "bad certificate")
        // For another owner.
        val otherOwner = SignedMessages.buildCert(ownerKey, viewer, serving.publicKey, now - 1000, now + 3_600_000L, request)
        rejected(viewerSide().check(SignedMessages.build(signer(otherOwner), owner, viewer, sid, 1, "ready", JSONObject(), now), now), "bad certificate")
        // A valid one, at a time before it was issued.
        val early = SignedMessages.buildCert(ownerKey, owner, serving.publicKey, now + 120_000L, now + 3_600_000L, request)
        rejected(viewerSide().check(SignedMessages.build(signer(early), owner, viewer, sid, 1, "ready", JSONObject(), now), now), "bad certificate")
        // For another request (pv-cert-2 names the request, D-079).
        val otherRequest = SignedMessages.buildCert(ownerKey, owner, serving.publicKey, now - 1000, now + 3_600_000L, "44444444-4444-4444-8444-444444444444")
        rejected(viewerSide().check(SignedMessages.build(signer(otherRequest), owner, viewer, sid, 1, "ready", JSONObject(), now), now), "bad certificate")
        assertNull(SignedMessages.certKey(otherRequest, owner, ownerKey.publicKey, now, request))
        // The certificate version is part of the signed text: a pv-cert-1
        // style certificate without the request does not verify.
        val noRequest = JSONObject(otherRequest.toString()).put("req", request)
        assertNull(SignedMessages.certKey(noRequest, owner, ownerKey.publicKey, now, request))
    }

    // The request signature (6.2): owner checks it under the requester's key.
    @Test
    fun requestSignatureBindsShareRequesterSidAndTime() {
        val share = "55555555-5555-4555-8555-555555555555"
        val sig = SignedMessages.signRequest(viewerKey, share, viewer, sid, now)
        assertTrue(SignedMessages.verifyRequest(viewerKey.publicKey, share, viewer, sid, now, sig))
        assertTrue(!SignedMessages.verifyRequest(ownerKey.publicKey, share, viewer, sid, now, sig))
        assertTrue(!SignedMessages.verifyRequest(viewerKey.publicKey, request, viewer, sid, now, sig))
        assertTrue(!SignedMessages.verifyRequest(viewerKey.publicKey, share, owner, sid, now, sig))
        assertTrue(!SignedMessages.verifyRequest(viewerKey.publicKey, share, viewer, "0".repeat(32), now, sig))
        assertTrue(!SignedMessages.verifyRequest(viewerKey.publicKey, share, viewer, sid, now + 1, sig))
        assertTrue(!SignedMessages.verifyRequest(viewerKey.publicKey, share, viewer, sid, now, "not base64!"))
        assertTrue(!SignedMessages.verifyRequest(viewerKey.publicKey, share, viewer, sid, now, ""))
    }
}
