package com.privatevault.app

import android.util.Base64
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import java.security.SecureRandom

// Shared by the Stage 5C1 server tests (docs/PHASE5C1_DESIGN.md Section 13):
// profiles with a key, the contact between two users brought to accepted
// whatever a previous run left, fresh shares, requests through the deployed
// function. Signatures sent to the server are random bytes: the server
// stores them and only the owner app checks them. Nothing here prints an
// id beyond its first characters, a token, or an address.
object ShareTestSupport {
    const val HANDLE_A = "t2_user_a"
    const val HANDLE_B = "t2_user_b"
    const val HANDLE_C = "t2_user_c"

    val service: RawServer get() = TestUsers.server

    fun sid(): String = ByteArray(16).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }

    fun sig(): String = Base64.encodeToString(ByteArray(64).also { SecureRandom().nextBytes(it) }, Base64.NO_WRAP)

    // The raised word of a refused call, or a failure.
    fun raised(block: () -> Unit): String {
        try {
            block()
        } catch (e: AccountException) {
            return e.raisedWord ?: fail("not a raised word: ${e.kind} ${e.code}").let { "" }
        }
        fail("the call was not refused")
        return ""
    }

    // The profile rows the tests need, each with a key.
    fun ensureProfiles() {
        TestUsers.ensure()
        ensureProfile(TestUsers.a, HANDLE_A)
        ensureProfile(TestUsers.b, HANDLE_B)
        TestUsers.c?.let { ensureProfile(it, HANDLE_C) }
    }

    private fun ensureProfile(s: Session, handle: String) {
        val own = try { service.ownProfile(s) } catch (e: AccountException) { null }
        val key = ByteArray(32).also { SecureRandom().nextBytes(it) }
        if (own == null) {
            service.createProfile(s, handle, handle, key)
        } else if (own.identityPublicKey == null) {
            service.updateProfile(s, null, key)
        }
    }

    fun contact(s: Session, other: Session): ContactRow? = service.myContacts(s).firstOrNull { it.otherId == other.userId }

    // Port of the check script: unblock both sides, accept a pending or
    // declined request from whichever side did not make it.
    fun bringToAccepted(x: Session, y: Session) {
        for ((s, o) in listOf(x to y, y to x)) {
            if (contact(s, o)?.state == "blocked") quiet { service.answerContact(s, o.userId, "unblock") }
        }
        val cx = contact(x, y)
        if (cx != null && (cx.state == "pending" || cx.state == "declined")) {
            if (cx.requestedByMe) quiet { service.answerContact(y, x.userId, "accept") }
            else quiet { service.answerContact(x, y.userId, "accept") }
        }
        if (contact(x, y) == null) {
            // No row yet: a share makes the request, the other side accepts.
            val c = service.createShare(x, handleOf(y))
            if (c.contactState == "pending") service.answerContact(y, x.userId, "accept")
            service.revokeShare(x, c.shareId)
        }
        assertEquals("accepted", contact(x, y)?.state)
    }

    fun handleOf(s: Session): String = when (s.userId) {
        TestUsers.a.userId -> HANDLE_A
        TestUsers.b.userId -> HANDLE_B
        else -> HANDLE_C
    }

    // A share from owner to recipient on an accepted contact.
    fun freshShare(owner: Session, recipient: Session): ShareCreated {
        bringToAccepted(owner, recipient)
        val c = service.createShare(owner, handleOf(recipient))
        assertEquals("accepted", c.contactState)
        return c
    }

    // A share attempt with no contact repair: the created share, or null
    // when the server refused.
    fun freshShareWithoutContactCheck(owner: Session, recipient: Session): ShareCreated? = try {
        service.createShare(owner, handleOf(recipient))
    } catch (e: AccountException) {
        if (e.raisedWord == null) throw e
        null
    }

    // action request through the function; the row is written unless the
    // status is 429 or 403.
    fun request(requester: Session, shareId: String, sid: String = sid()): FunctionResult =
        service.viewRequest(requester, shareId, sid, System.currentTimeMillis(), sig())

    fun state(s: Session, requestId: String): RequestRow = service.requestState(s, requestId) ?: fail("no state for ${requestId.take(8)}").let { throw IllegalStateException() }

    // No device rows for the test users: every push answers no_device.
    fun clearDevices() {
        quiet { service.removeDevice(TestUsers.a) }
        quiet { service.removeDevice(TestUsers.b) }
        TestUsers.c?.let { c -> quiet { service.removeDevice(c) } }
    }

    fun quiet(block: () -> Unit) {
        try { block() } catch (e: AccountException) { }
    }

    fun json(vararg pairs: Pair<String, Any?>): JSONObject = JSONObject().also { o -> for ((k, v) in pairs) o.put(k, v) }
}
