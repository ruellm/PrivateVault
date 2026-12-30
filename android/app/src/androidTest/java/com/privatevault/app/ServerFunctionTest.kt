package com.privatevault.app

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.security.SecureRandom

// T2 against the deployed functions (docs/PHASE5B_DESIGN.md Sections 7 and
// 8): turn-credentials and wake through the account service and raw calls.
// Credentials and tokens are checked for shape and never printed.
@RunWith(AndroidJUnit4::class)
class ServerFunctionTest {
    private lateinit var s: RawServer

    @Before
    fun setUp() {
        TestUsers.ensure()
        s = TestUsers.server
    }

    private fun sid(): String = ByteArray(16).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }

    @Test
    fun turnCredentialsNeedABearer() {
        assertEquals(401, s.raw("POST", "/functions/v1/turn-credentials", null, "{}").status)
        try {
            s.turnCredentials(Session("not-a-token", "", Long.MAX_VALUE, TestUsers.a.userId))
            fail("accepted a bad token")
        } catch (e: AccountException) {
            assertEquals(AccountException.Kind.Unauthorized, e.kind)
        }
    }

    @Test
    fun turnCredentialsHaveStunAndTurnEntries() {
        val servers = s.turnCredentials(TestUsers.a)
        val urls = servers.flatMap { it.urls }
        assertTrue(urls.toString(), urls.any { it.startsWith("stun:") })
        val turn = servers.filter { it.urls.any { u -> u.startsWith("turn:") } }
        // 503 not_configured would have thrown Unavailable; the project has both secrets.
        assertEquals(1, turn.size)
        val t = turn[0]
        assertTrue(t.urls.any { it.endsWith("?transport=udp") } && t.urls.any { it.endsWith("?transport=tcp") })
        assertFalse(t.urls.any { it.startsWith("turns:") })
        assertNotNull(t.username); assertNotNull(t.credential)
        // coturn REST form: <expiry>:<user id>, expiry about an hour ahead.
        val parts = t.username!!.split(":")
        assertEquals(2, parts.size)
        assertEquals(TestUsers.a.userId, parts[1])
        val expiry = parts[0].toLong()
        val ahead = expiry - System.currentTimeMillis() / 1000
        assertTrue("expiry $ahead s ahead", ahead in 3000..3700)
        // base64 of 20 HMAC-SHA1 bytes.
        assertEquals(28, t.credential!!.length)
        assertTrue(t.credential!!.endsWith("="))
    }

    @Test
    fun wakeNeedsABearerAndValidArguments() {
        assertEquals(401, s.raw("POST", "/functions/v1/wake", null, JSONObject().put("target", TestUsers.b.userId).put("sid", sid()).toString()).status)
        val bad = s.wake(TestUsers.a, "not-a-uuid", sid())
        assertEquals(400, bad.status)
        assertEquals(WakeOutcome.Failed, bad.outcome)
        assertEquals(400, s.wake(TestUsers.a, TestUsers.b.userId, "short").status)
        assertEquals(400, s.wake(TestUsers.a, TestUsers.a.userId, sid()).status)
    }

    @Test
    fun wakeWithoutADeviceThenRateLimited() {
        val a = TestUsers.a; val b = TestUsers.b
        s.removeDevice(b)
        val none = s.wake(a, b.userId, sid())
        // 429 when a run less than 10 s ago used the same pair.
        if (none.outcome == WakeOutcome.RateLimited) { Thread.sleep(10_500); }
        val none2 = if (none.outcome == WakeOutcome.RateLimited) s.wake(a, b.userId, sid()) else none
        assertEquals("status ${none2.status}", WakeOutcome.NoDevice, none2.outcome)

        // A made-up token: FCM refuses it, the row stays, and the second call
        // inside 10 s is refused by the limit whatever the first answered.
        s.registerDevice(b, "pv-test-" + sid())
        try {
            Thread.sleep(10_500)
            val first = s.wake(a, b.userId, sid())
            assertTrue("status ${first.status}", first.outcome == WakeOutcome.Failed || first.outcome == WakeOutcome.StaleDevice)
            assertTrue(first.status == 502 || first.status == 410)
            val second = s.wake(a, b.userId, sid())
            assertEquals("status ${second.status}", WakeOutcome.RateLimited, second.outcome)
            // The other direction has its own limit.
            val reverse = s.wake(b, a.userId, sid())
            assertTrue("status ${reverse.status}", reverse.outcome != WakeOutcome.RateLimited)
        } finally {
            s.removeDevice(b)
        }
    }
}
