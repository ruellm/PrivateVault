package com.privatevault.app

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.security.SecureRandom

// T2 against the real project: the devices table of 0003_signaling.sql
// (docs/PHASE5B_DESIGN.md Section 8, checkpoint change 5). Clients write only
// through register_device; the token column has no client grant.
@RunWith(AndroidJUnit4::class)
class DevicesTest {
    private lateinit var s: RawServer
    private lateinit var a: Session
    private lateinit var b: Session

    @Before
    fun setUp() {
        TestUsers.ensure()
        s = TestUsers.server
        a = TestUsers.a
        b = TestUsers.b
        s.removeDevice(a)
        s.removeDevice(b)
    }

    private fun token() = "pv-test-" + ByteArray(12).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }

    private fun rows(session: Session): JSONArray =
        JSONArray(s.raw("GET", "/rest/v1/devices?select=user_id,updated_at", session.accessToken, null).body)

    @Test
    fun directWritesAreRefused() {
        val insert = s.raw("POST", "/rest/v1/devices", a.accessToken, JSONObject().put("user_id", a.userId).put("fcm_token", token()).toString())
        assertTrue(insert.body.take(120), insert.status == 401 || insert.status == 403)
        assertEquals("42501", insert.code)
        s.registerDevice(a, token())
        val update = s.raw("PATCH", "/rest/v1/devices?user_id=eq.${a.userId}", a.accessToken, JSONObject().put("fcm_token", token()).toString())
        assertTrue(update.body.take(120), update.status == 401 || update.status == 403)
        assertEquals("42501", update.code)
    }

    @Test
    fun registerCreatesThenReplacesAndMovesBetweenUsers() {
        val t = token()
        s.registerDevice(a, t)
        val r1 = rows(a)
        assertEquals(1, r1.length())
        assertEquals(a.userId, r1.getJSONObject(0).getString("user_id"))
        val first = r1.getJSONObject(0).getString("updated_at")
        Thread.sleep(1100)
        s.registerDevice(a, token())
        val r2 = rows(a)
        assertEquals(1, r2.length())
        assertNotEquals(first, r2.getJSONObject(0).getString("updated_at"))

        // B registers with the token A has now: A's row goes, B's is created.
        s.registerDevice(a, t)
        s.registerDevice(b, t)
        assertEquals(0, rows(a).length())
        val rb = rows(b)
        assertEquals(1, rb.length())
        assertEquals(b.userId, rb.getJSONObject(0).getString("user_id"))
    }

    @Test
    fun selectShowsOwnRowWithoutTheToken() {
        s.registerDevice(a, token())
        s.registerDevice(b, token())
        val ra = rows(a)
        assertEquals(1, ra.length())
        assertEquals(a.userId, ra.getJSONObject(0).getString("user_id"))
        assertFalse(ra.getJSONObject(0).has("fcm_token"))
        val tokenCol = s.raw("GET", "/rest/v1/devices?select=fcm_token", a.accessToken, null)
        assertTrue(tokenCol.body.take(120), tokenCol.status == 401 || tokenCol.status == 403)
        assertEquals("42501", tokenCol.code)
        val star = s.raw("GET", "/rest/v1/devices", a.accessToken, null)
        assertEquals("42501", star.code)
    }

    @Test
    fun deleteReachesOnlyTheOwnRow() {
        s.registerDevice(a, token())
        val byB = s.raw("DELETE", "/rest/v1/devices?user_id=eq.${a.userId}", b.accessToken, null, "count=exact")
        assertEquals(byB.body.take(120), 204, byB.status)
        assertEquals(1, rows(a).length())
        s.removeDevice(a)
        assertEquals(0, rows(a).length())
        // Asking for the whole deleted row back selects the token column: refused.
        s.registerDevice(a, token())
        val rep = s.raw("DELETE", "/rest/v1/devices?user_id=eq.${a.userId}", a.accessToken, null, "return=representation")
        assertEquals("42501", rep.code)
        assertTrue(rows(a).length() == 1)
    }
}
