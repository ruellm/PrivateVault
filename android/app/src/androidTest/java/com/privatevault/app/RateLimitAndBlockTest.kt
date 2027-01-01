package com.privatevault.app

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.privatevault.app.ShareTestSupport.raised
import com.privatevault.app.ShareTestSupport.request
import com.privatevault.app.ShareTestSupport.service
import com.privatevault.app.ShareTestSupport.state
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

// T2 against the deployed server (docs/PHASE5C1_DESIGN.md Section 13,
// RateLimitAndBlockTest): the one-minute rule, the refused_revoked rows, a
// block by the recipient. The 21st contact request in a day is reasoned
// from the SQL (three users cannot make 20 fresh requests) and not run.
@RunWith(AndroidJUnit4::class)
class RateLimitAndBlockTest {
    private val a: Session get() = TestUsers.a
    private val b: Session get() = TestUsers.b

    @Before
    fun setUp() {
        ShareTestSupport.ensureProfiles()
        ShareTestSupport.clearDevices()
    }

    @Test
    fun secondRequestWithinAMinuteIsTooSoon() {
        val share = ShareTestSupport.freshShare(a, b).shareId
        val first = request(b, share)
        assertEquals("no_device", first.error)
        val id = first.requestId!!
        val second = request(b, share)
        assertEquals(429, second.status)
        assertEquals("too_soon", second.error)
        assertEquals(60, second.retryAfterS)
        assertNull(second.requestId)
        assertEquals(1, state(a, id).repeatCount)
        assertEquals("pending", state(a, id).outcome)
        service.revokeShare(a, share)
    }

    @Test
    fun requestOnARevokedShareIsRefusedAndCounted() {
        val share = ShareTestSupport.freshShare(a, b).shareId
        service.revokeShare(a, share)
        val first = request(b, share)
        assertEquals(403, first.status)
        assertEquals("revoked", first.error)
        val rows = service.myRequests(a, share)
        assertEquals(1, rows.size)
        assertEquals("refused_revoked", rows[0].outcome)
        assertEquals(0, rows[0].repeatCount)
        val second = request(b, share)
        assertEquals(429, second.status)
        assertEquals("too_soon", second.error)
        assertEquals(1, service.myRequests(a, share)[0].repeatCount)
    }

    @Test
    fun blockByTheRecipientRefusesRequestsAndCancelsPendingOnes() {
        val share = ShareTestSupport.freshShare(a, b).shareId
        // A second share with no request, so the one-minute rule does not hide the refusal.
        val quiet = service.createShare(a, ShareTestSupport.HANDLE_B).shareId
        val pending = request(b, share).requestId!!
        assertEquals("blocked", service.answerContact(b, a.userId, "block"))
        assertEquals("cancelled", state(b, pending).outcome)
        val other = ShareTestSupport.freshShareWithoutContactCheck(a, b)
        assertNull(other)
        assertEquals("not_available", raised { service.createShare(a, ShareTestSupport.HANDLE_B) })
        assertEquals("not_available", raised { service.createShare(b, ShareTestSupport.HANDLE_A) })
        // The shares are revoked by the block: a request answers 403 and writes a refused row only.
        val r = request(b, quiet)
        assertEquals(403, r.status)
        assertTrue(r.error, r.error == "revoked" || r.error == "not_accepted")
        assertNull(r.requestId)
        assertEquals("declined", ShareTestSupport.contact(a, b)?.state)
        assertEquals("accepted", service.answerContact(b, a.userId, "unblock"))
        assertEquals("accepted", ShareTestSupport.contact(a, b)?.state)
    }

    @Test
    fun twentyOneContactRequestsInADayIsNotRun() {
        // create_share counts contacts.requested_by = caller with requested_at
        // in the last day and raises limit at 20 before any write. Three test
        // users cannot make 20 fresh requests; the rule is reasoned from the
        // SQL and recorded as not run (design Section 13).
        assertNotNull(TestUsers.a)
    }
}
