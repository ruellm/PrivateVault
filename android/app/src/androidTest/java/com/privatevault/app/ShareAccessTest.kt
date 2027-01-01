package com.privatevault.app

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.privatevault.app.ShareTestSupport.raised
import com.privatevault.app.ShareTestSupport.service
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

// T2 against the deployed server (docs/PHASE5C1_DESIGN.md Section 13,
// ShareAccessTest, checkpoint change 1): the three tables answer 42501 to
// every direct statement; reads go through the functions, which give each
// side only its own columns; the topic helper admits the two members.
@RunWith(AndroidJUnit4::class)
class ShareAccessTest {
    private val a: Session get() = TestUsers.a
    private val b: Session get() = TestUsers.b
    private lateinit var shareId: String
    private lateinit var requestId: String

    @Before
    fun setUp() {
        ShareTestSupport.ensureProfiles()
        ShareTestSupport.clearDevices()
        shareId = ShareTestSupport.freshShare(a, b).shareId
        val r = ShareTestSupport.request(b, shareId)
        assertNotNull(r.error, r.requestId)
        requestId = r.requestId!!
    }

    private fun refused(r: RawServer.Raw, what: String) {
        assertTrue("$what: status ${r.status}", r.status == 401 || r.status == 403)
        assertEquals("$what: code", "42501", r.code)
    }

    @Test
    fun directStatementsOnEveryTableAreRefused() {
        val zero = "00000000-0000-0000-0000-000000000000"
        for (t in listOf("contacts", "shares", "view_requests")) {
            val filter = if (t == "contacts") "?user_a=eq.${a.userId}" else "?id=eq.$zero"
            val patch = when (t) {
                "contacts" -> JSONObject().put("state", "accepted")
                "shares" -> JSONObject().put("kind", "photo")
                else -> JSONObject().put("outcome", "viewed")
            }.toString()
            for ((who, tok) in listOf("A" to a.accessToken, "B" to b.accessToken, "C" to TestUsers.c?.accessToken, "anon" to null)) {
                if (who == "C" && tok == null) continue
                refused(service.raw("GET", "/rest/v1/$t?select=*&limit=1", tok, null), "$who select $t")
                refused(service.raw("POST", "/rest/v1/$t", tok, "{}"), "$who insert $t")
                refused(service.raw("PATCH", "/rest/v1/$t$filter", tok, patch), "$who update $t")
                refused(service.raw("DELETE", "/rest/v1/$t$filter", tok, null), "$who delete $t")
            }
        }
        refused(service.raw("GET", "/rest/v1/view_requests?select=id&limit=1", a.accessToken, null), "one column")
    }

    @Test
    fun functionReadsGiveEachSideItsOwnColumns() {
        val forA = service.requestState(a, requestId)!!
        val forB = service.requestState(b, requestId)!!
        assertNotNull(forA.sid)
        assertNotNull(forA.requestSig)
        assertNull(forA.viewCode)
        assertNull(forB.sid)
        assertNull(forB.requestSig)
        assertNull(forB.viewCode)
        assertEquals("allowed", service.answerRequest(a, requestId, "allowed").status)
        assertNotNull(service.requestState(a, requestId)!!.viewCode)
        assertNull(service.requestState(b, requestId)!!.viewCode)
        assertEquals(ShareTestSupport.HANDLE_B, forA.requesterHandle)
    }

    @Test
    fun outsiderSeesNothing() {
        val c = TestUsers.ensureC()
        assertTrue(service.sharedWithMe(c).none { it.shareId == shareId })
        assertTrue(service.myShares(c).none { it.shareId == shareId })
        assertTrue(service.myPendingRequests(c).none { it.id == requestId })
        assertEquals("not_member", raised { service.requestState(c, requestId) })
        assertEquals("not_owner", raised { service.myRequests(c, shareId) })
        assertEquals("not_owner", raised { service.revokeShare(c, shareId) })
        assertEquals("not_requester", raised { service.cancelRequest(c, requestId) })
        assertEquals("not_owner", raised { service.answerRequest(c, requestId, "allowed") })
        assertEquals("not_member", raised { service.reportClosed(c, requestId, "viewed") })
        assertEquals("not_member", raised { service.reportOpened(c, requestId) })
        assertEquals("not_owner", raised { service.reportSent(c, requestId) })
        assertEquals("not_owner", raised { service.reportReceipt(c, requestId) })
        assertEquals(403, service.viewRepush(c, requestId).status)
        assertEquals(403, service.viewCancel(c, requestId).status)
        assertEquals(403, service.viewRetry(c, requestId, ShareTestSupport.sid()).status)
        assertEquals(403, service.viewShared(c, shareId).status)
        val r = ShareTestSupport.request(c, shareId)
        assertEquals(403, r.status)
        assertNull(r.requestId)
    }

    private fun topicAllowed(s: Session, topic: String): Boolean {
        val r = service.raw("POST", "/rest/v1/rpc/view_topic_allowed", s.accessToken, JSONObject().put("topic", topic).toString())
        assertEquals(r.body, 200, r.status)
        return r.body.trim() == "true"
    }

    @Test
    fun topicHelperAdmitsTheTwoMembersOnly() {
        val topic = Topics.view(requestId)
        assertTrue(topicAllowed(a, topic))
        assertTrue(topicAllowed(b, topic))
        TestUsers.c?.let { assertFalse(topicAllowed(it, topic)) }
        assertFalse(topicAllowed(a, "view:junk"))
        assertFalse(topicAllowed(a, ""))
        assertFalse(topicAllowed(a, "$topic:x"))
        assertFalse(topicAllowed(a, "pair:${a.userId}:${b.userId}"))
        assertEquals("denied", service.answerRequest(a, requestId, "denied").status)
        assertFalse(topicAllowed(a, topic))
        assertFalse(topicAllowed(b, topic))
    }
}
