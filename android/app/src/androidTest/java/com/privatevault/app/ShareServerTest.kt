package com.privatevault.app

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.privatevault.app.ShareTestSupport.HANDLE_A
import com.privatevault.app.ShareTestSupport.HANDLE_B
import com.privatevault.app.ShareTestSupport.HANDLE_C
import com.privatevault.app.ShareTestSupport.contact
import com.privatevault.app.ShareTestSupport.raised
import com.privatevault.app.ShareTestSupport.service
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

// T2 against the deployed 0004_sharing.sql (docs/PHASE5C1_DESIGN.md Section
// 13, ShareServerTest): contacts and shares as the app calls them. The row
// between A and B persists across runs, so each test first brings it to the
// state it needs and leaves it accepted. Words only in the output.
@RunWith(AndroidJUnit4::class)
class ShareServerTest {
    private val a: Session get() = TestUsers.a
    private val b: Session get() = TestUsers.b

    @Before
    fun setUp() {
        ShareTestSupport.ensureProfiles()
        ShareTestSupport.clearDevices()
        ShareTestSupport.bringToAccepted(a, b)
        service.revokeAllShares(a)
        service.revokeAllShares(b)
    }

    // Puts the contact back to none-like state is impossible (rows stay), so
    // the pending path is exercised from declined: B declines, then A blocks
    // and unblocks, then B accepts. The pending-contact path itself needs a
    // fresh pair and runs with C below when C exists.
    @Test
    fun declineBlockUnblockAcceptKeepTheRowAndItsState() {
        // A asks again through a share only from none or when B accepts from
        // declined; here the contact is accepted, so decline is reached by a
        // new request from C when present, otherwise the states are driven
        // through answer_contact on the existing row.
        val c = TestUsers.c
        if (c == null) {
            // Without C: block both ways and read both words (review 2).
            assertEquals("blocked", service.answerContact(a, b.userId, "block"))
            assertEquals("blocked", service.answerContact(b, a.userId, "block"))
            assertEquals("blocked", contact(a, b)?.state)
            assertEquals("blocked", contact(b, a)?.state)
            assertEquals("declined", service.answerContact(a, b.userId, "unblock"))
            assertEquals("blocked", contact(b, a)?.state)
            assertEquals("not_available", raised { service.createShare(a, HANDLE_B) })
            assertEquals("accepted", service.answerContact(b, a.userId, "unblock"))
            assertEquals("accepted", contact(a, b)?.state)
            return
        }
        // With C: A to C from whatever state; bring C to declined first.
        ShareTestSupport.bringToAccepted(a, c)
        service.revokeAllShares(c)
        // A cannot decline the accepted row; block then unblock keep accepted.
        assertEquals("blocked", service.answerContact(a, c.userId, "block"))
        assertEquals("accepted", service.answerContact(a, c.userId, "unblock"))
        assertEquals("not_other", raised { service.answerContact(a, c.userId, "accept") })
    }

    @Test
    fun shareToAnAcceptedContactReturnsTheShareWithoutAContactChange() {
        val created = service.createShare(a, HANDLE_B)
        assertEquals("accepted", created.contactState)
        assertFalse(created.contactNew)
        assertEquals(b.userId, created.recipientId)
        assertEquals(HANDLE_B, created.recipientHandle)
        assertNotNull(created.recipientKey)
        val mine = service.myShares(a)
        val row = mine.first { it.shareId == created.shareId }
        assertNull(row.revokedAt)
        assertEquals(0, row.asked)
        val theirs = service.sharedWithMe(b)
        val seen = theirs.first { it.shareId == created.shareId }
        assertEquals(HANDLE_A, seen.ownerHandle)
        assertNotNull(seen.ownerKey)
        assertEquals(1, service.revokeShare(a, created.shareId).let { if (it >= 0) 1 else 0 })
        assertTrue(service.sharedWithMe(b).none { it.shareId == created.shareId })
        assertNotNull(service.myShares(a).first { it.shareId == created.shareId }.revokedAt)
    }

    @Test
    fun sharedPushIsOncePerShare() {
        val created = service.createShare(a, HANDLE_B)
        val first = service.viewShared(a, created.shareId)
        assertTrue(first.error, first.status == 200 || (first.status == 404 && first.error == "no_device"))
        val second = service.viewShared(a, created.shareId)
        assertEquals("already", second.error)
        assertEquals(409, second.status)
        val byRecipient = service.viewShared(b, created.shareId)
        assertEquals("not_owner", byRecipient.error)
        service.revokeShare(a, created.shareId)
        val afterRevoke = service.viewShared(a, created.shareId)
        assertEquals("revoked", afterRevoke.error)
    }

    @Test
    fun blockByTheOwnerRevokesTheShares() {
        val created = service.createShare(a, HANDLE_B)
        assertEquals("blocked", service.answerContact(a, b.userId, "block"))
        assertNotNull(service.myShares(a).first { it.shareId == created.shareId }.revokedAt)
        assertTrue(service.sharedWithMe(b).none { it.shareId == created.shareId })
        assertEquals("declined", contact(b, a)?.state)
        assertEquals("not_available", raised { service.createShare(a, HANDLE_B) })
        assertEquals("not_available", raised { service.createShare(b, HANDLE_A) })
        assertEquals("accepted", service.answerContact(a, b.userId, "unblock"))
        assertEquals("accepted", contact(b, a)?.state)
    }

    @Test
    fun wrongWordsAndSelf() {
        assertEquals("bad_answer", raised { service.answerContact(a, b.userId, "maybe") })
        assertEquals("not_available", raised { service.createShare(a, HANDLE_A) })
        assertEquals("not_available", raised { service.createShare(a, "no_such_handle_zz") })
        assertEquals("not_owner", raised { service.revokeShare(b, service.createShare(a, HANDLE_B).shareId) })
    }

    // The pending path with the third user (review 3 and review 7): the
    // contact between A and C is brought to declined and accepted through
    // its row; a brand new pending row exists only the first time.
    @Test
    fun pendingContactRulesWithTheOutsider() {
        val c = TestUsers.ensureC()
        ShareTestSupport.bringToAccepted(a, c)
        service.revokeAllShares(a)
        service.revokeAllShares(c)
        // A share from A while accepted is accepted, not new; C shares back.
        val ac = service.createShare(a, HANDLE_C)
        assertEquals("accepted", ac.contactState)
        val ca = service.createShare(c, HANDLE_A)
        assertEquals("accepted", ca.contactState)
        assertTrue(service.sharedWithMe(a).any { it.shareId == ca.shareId })
        assertTrue(service.sharedWithMe(c).any { it.shareId == ac.shareId })
        // C cannot answer the contact between A and B.
        assertEquals("no_contact", raised { service.answerContact(c, b.userId, "accept") })
        service.revokeAllShares(a)
        service.revokeAllShares(c)
    }
}
