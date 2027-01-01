package com.privatevault.app

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

// T2 against the deployed turn-credentials function (docs/PHASE5B_DESIGN.md
// Section 7) through the account service and raw calls. Credentials are
// checked for shape and never printed. The wake tests went with the wake
// function (Stage 5C1, P5C-22); request-view is covered by RequestStateTest
// and RateLimitAndBlockTest.
@RunWith(AndroidJUnit4::class)
class ServerFunctionTest {
    private lateinit var s: RawServer

    @Before
    fun setUp() {
        TestUsers.ensure()
        s = TestUsers.server
    }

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
}
