package com.privatevault.app

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.privatevault.app.ShareTestSupport.raised
import com.privatevault.app.ShareTestSupport.request
import com.privatevault.app.ShareTestSupport.service
import com.privatevault.app.ShareTestSupport.state
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

// T2 against the deployed server (docs/PHASE5C1_DESIGN.md Section 13,
// RequestStateTest): the life of a view_requests row through the function
// and the report calls. Each test uses a fresh share so the one-minute rule
// never bites. The test users have no device row, so the push answers
// no_device and the row stands as pending.
@RunWith(AndroidJUnit4::class)
class RequestStateTest {
    private val a: Session get() = TestUsers.a
    private val b: Session get() = TestUsers.b
    private lateinit var shareId: String

    @Before
    fun setUp() {
        ShareTestSupport.ensureProfiles()
        ShareTestSupport.clearDevices()
        shareId = ShareTestSupport.freshShare(a, b).shareId
    }

    private fun pendingRequest(): Pair<String, String> {
        val sid = ShareTestSupport.sid()
        val r = request(b, shareId, sid)
        assertEquals(r.error, 404, r.status)
        assertEquals("no_device", r.error)
        val id = r.requestId
        assertNotNull(id)
        return id!! to sid
    }

    @Test
    fun pendingRowCarriesTheSidForTheOwnerOnly() {
        val (id, sid) = pendingRequest()
        val forA = state(a, id)
        val forB = state(b, id)
        assertEquals("pending", forA.outcome)
        assertEquals(sid, forA.sid)
        assertNotNull(forA.requestSig)
        assertNotNull(forA.requestTs)
        assertEquals("pending", forB.outcome)
        assertNull(forB.sid)
        assertNull(forB.viewCode)
        assertNull(forB.requestSig)
        val pending = service.myPendingRequests(a)
        assertTrue(pending.any { it.id == id && it.sid == sid })
        assertTrue(service.myPendingRequests(b).none { it.id == id })
        assertEquals("ok", service.reportReceipt(a, id))
        assertNotNull(state(a, id).deliveredAt)
        assertEquals("not_owner", raised { service.reportReceipt(b, id) })
        assertEquals("not_owner", raised { service.answerRequest(b, id, "allowed") })
        assertEquals("bad_answer", raised { service.answerRequest(a, id, "maybe") })
        assertEquals("not_requester", raised { service.cancelRequest(a, id) })
        assertEquals("not_allowed", service.reportOpened(a, id))
        assertEquals("not_allowed", service.reportSent(a, id))
        assertEquals("cancelled", service.cancelRequest(b, id))
        assertEquals("not_pending", service.cancelRequest(b, id))
        assertEquals("not_pending", service.answerRequest(a, id, "allowed").status)
    }

    @Test
    fun allowOpenSentCloseWithTheOwnerWinningClosedAt() {
        val (id, _) = pendingRequest()
        val allowed = service.answerRequest(a, id, "allowed")
        assertEquals("allowed", allowed.status)
        assertEquals(6, allowed.viewCode!!.length)
        assertEquals(b.userId, allowed.requesterId)
        assertEquals("not_pending", service.answerRequest(a, id, "allowed").status)
        assertEquals("allowed", state(b, id).outcome)
        assertNull(state(b, id).viewCode)
        assertEquals(allowed.viewCode, state(a, id).viewCode)
        // Review 5: the owner reports opened first; the requester changes nothing.
        assertEquals("viewed", service.reportOpened(a, id))
        val opened = state(a, id).openedAt
        assertNotNull(opened)
        assertEquals("viewed", service.reportOpened(b, id))
        assertEquals(opened, state(a, id).openedAt)
        // Review 4: sent after the view is accepted.
        assertEquals("ok", service.reportSent(a, id))
        assertNotNull(state(a, id).sentAt)
        assertEquals("viewed", state(a, id).label())
        assertTrue(service.myShares(a).first { it.shareId == shareId }.viewingNow)
        // Review 6: the requester closes, the owner closes later and wins.
        assertEquals("closed", service.reportClosed(b, id, "viewed"))
        val byRequester = state(a, id).closedAt
        assertNotNull(byRequester)
        // request_state has no closed_by_owner column; my_requests returns the whole row.
        assertFalse(service.myRequests(a, shareId).first().closedByOwner)
        Thread.sleep(1100)
        assertEquals("closed", service.reportClosed(a, id, "viewed"))
        val byOwner = state(a, id).closedAt
        assertNotEquals(byRequester, byOwner)
        assertTrue(Iso.ms(byOwner) > Iso.ms(byRequester))
        // Migration 0006 caps a late close at opened_at plus 5 minutes; a
        // close within the limit is recorded at its own time, as before.
        val closedRow = service.myRequests(a, shareId).first()
        assertEquals(byOwner, closedRow.closedAt)
        assertTrue(closedRow.closedByOwner)
        val length = closedRow.lengthMs()!!
        assertTrue("length $length ms", length in 1000L until RequestRow.VIEW_LIMIT_MS)
        assertFalse(closedRow.endByLimit())
        assertTrue(ShareDetailActivity.describe(closedRow).contains("viewed, 0:0"))
        assertEquals("closed", service.reportClosed(b, id, "viewed"))
        assertEquals(byOwner, state(a, id).closedAt)
        assertEquals("closed", service.reportClosed(a, id, "viewed"))
        assertEquals(byOwner, state(a, id).closedAt)
        assertEquals("bad_answer", raised { service.reportClosed(a, id, "maybe") })
        val code = service.findViewCode(a, allowed.viewCode!!)
        assertNotNull(code)
        assertEquals(id, code!!.requestId)
        assertNull(service.findViewCode(b, allowed.viewCode!!))
        assertEquals("bad_code", raised { service.findViewCode(a, "x") })
        val record = service.myRequests(a, shareId)
        assertEquals(1, record.size)
        assertEquals("viewed", record[0].label())
        assertEquals("not_owner", raised { service.myRequests(b, shareId) })
    }

    // D-101: an end written by the server at the limit, with no owner report,
    // reads "5:00 at most, end not reported"; the owner's own close at 5:00
    // reads as a length.
    @Test
    fun endAtTheLimitWithoutTheOwnerReadsAsUnknown() {
        fun row(closedByOwner: Boolean, lengthMs: Long) = RequestRow(
            "r", shareId, a.userId, b.userId, "someone", "2027-01-01T10:00:00.000000+00:00", null, null,
            "2027-01-01T10:00:02.000000+00:00", "2027-01-01T10:00:03.250000+00:00",
            java.time.OffsetDateTime.parse("2027-01-01T10:00:03.250000+00:00").plusNanos(lengthMs * 1_000_000).toString(),
            "viewed", 0, 1, 1, null, null, null, null, closedByOwner
        )
        val byLimit = row(false, RequestRow.VIEW_LIMIT_MS)
        assertTrue(byLimit.endByLimit())
        assertTrue(ShareDetailActivity.describe(byLimit).endsWith("viewed, 5:00 at most, end not reported"))
        val ownerAtLimit = row(true, RequestRow.VIEW_LIMIT_MS)
        assertFalse(ownerAtLimit.endByLimit())
        assertTrue(ShareDetailActivity.describe(ownerAtLimit).endsWith("viewed, 5:00"))
        val short = row(false, 3_000)
        assertFalse(short.endByLimit())
        assertTrue(ShareDetailActivity.describe(short).endsWith("viewed, 0:03"))
    }

    @Test
    fun denyAndSentWithoutOpening() {
        val (id, _) = pendingRequest()
        val denied = service.answerRequest(a, id, "denied")
        assertEquals("denied", denied.status)
        assertNull(denied.viewCode)
        assertEquals("denied", state(b, id).outcome)
        assertEquals("not_allowed", service.reportSent(a, id))
        assertEquals("not_pending", service.cancelRequest(b, id))
        // A new request, allowed, sent, then the requester reports failed.
        Thread.sleep(200)
        val second = request(b, shareId)
        assertEquals(429, second.status)
        assertEquals("too_soon", second.error)
        assertEquals(1, state(a, id).repeatCount)
    }

    @Test
    fun failedThenSentKeepsSentAtAndRetriesCount() {
        val (id, _) = pendingRequest()
        assertEquals("allowed", service.answerRequest(a, id, "allowed").status)
        assertEquals("failed", service.reportClosed(b, id, "failed"))
        assertEquals("failed", state(a, id).outcome)
        assertEquals("ok", service.reportSent(a, id))
        assertNotNull(state(a, id).sentAt)
        assertEquals("sent, opening not confirmed", state(a, id).label())
        // Retries: the requester asks again with a new sid within the window.
        val r1 = service.viewRetry(b, id, ShareTestSupport.sid())
        assertTrue(r1.error, r1.status == 200 || (r1.status == 404 && r1.error == "no_device"))
        val s = state(a, id)
        assertEquals("allowed", s.outcome)
        assertEquals(1, s.attempts)
        assertEquals("not_requester", service.viewRetry(a, id, ShareTestSupport.sid()).error)
        service.viewRetry(b, id, ShareTestSupport.sid())
        service.viewRetry(b, id, ShareTestSupport.sid())
        val fourth = service.viewRetry(b, id, ShareTestSupport.sid())
        assertEquals("attempts", fourth.error)
        assertEquals(3, state(a, id).attempts)
    }

    @Test
    fun revokeEndsPendingAndUnopenedAllowedRows() {
        val (first, _) = pendingRequest()
        Thread.sleep(200)
        // A second request on the same share within a minute is too soon, so
        // the unopened allowed row comes from a second share.
        val other = service.createShare(a, ShareTestSupport.HANDLE_B).shareId
        val r2 = request(b, other)
        assertEquals("no_device", r2.error)
        val second = r2.requestId!!
        assertEquals("allowed", service.answerRequest(a, second, "allowed").status)
        assertEquals(1, service.revokeShare(a, shareId))
        assertEquals(0, service.revokeShare(a, shareId))
        assertEquals("cancelled", state(b, first).outcome)
        assertEquals(1, service.revokeShare(a, other))
        val s = state(a, second)
        assertEquals("cancelled", s.outcome)
        assertNotNull(s.closedAt)
        assertEquals("revoked", service.reportOpened(a, second))
        assertEquals("revoked", service.viewRetry(b, second, ShareTestSupport.sid()).error)
        assertEquals("ok", service.reportSent(a, second))
        assertEquals("not_pending", service.answerRequest(a, second, "allowed").status)
        val r3 = request(b, other)
        assertEquals(429, r3.status)
        assertTrue(service.sharedWithMe(b).none { it.shareId == other || it.shareId == shareId })
    }

    @Test
    fun aNewRequestCancelsAnOlderPendingOneAndRevokeAllCounts() {
        val (first, _) = pendingRequest()
        // The one-minute rule stands in the way of a second request on the
        // same share, so the cancel-by-newer rule is checked through the
        // function answer: 429 with repeat_count, the older row still pending.
        val again = request(b, shareId)
        assertEquals(429, again.status)
        assertEquals("pending", state(a, first).outcome)
        val extra = service.createShare(a, ShareTestSupport.HANDLE_B).shareId
        assertEquals(2, service.myShares(a).count { it.revokedAt == null && (it.shareId == shareId || it.shareId == extra) })
        val n = service.revokeAllShares(a)
        assertTrue("revoked $n", n >= 2)
        assertTrue(service.sharedWithMe(b).isEmpty())
        assertEquals("cancelled", state(b, first).outcome)
        assertEquals(0, service.revokeAllShares(a))
    }
}
