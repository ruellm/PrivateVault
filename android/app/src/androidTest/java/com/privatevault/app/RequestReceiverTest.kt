package com.privatevault.app

import android.app.NotificationManager
import android.content.Context
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

// T2: the push handler and the inbox (docs/PHASE5C1_DESIGN.md Section 8.1)
// on the app process with test user A adopted as the account. The vault is
// locked during the test, so a taken request posts the notification. The
// receipt report runs against the server with a made-up request id and is
// refused there, which the handler logs and ignores.
@RunWith(AndroidJUnit4::class)
class RequestReceiverTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val app: PvApp get() = context.applicationContext as PvApp
    private var hadSession: Session? = null

    @Before
    fun setUp() {
        TestUsers.ensure()
        InstrumentationRegistry.getInstrumentation().uiAutomation
            .grantRuntimePermission(context.packageName, android.Manifest.permission.POST_NOTIFICATIONS)
        hadSession = app.accounts.session
        app.accounts.adopt(TestUsers.a)
        app.lock.lock("test")
        for (p in app.inbox.all()) app.inbox.remove(p.id, "test")
    }

    @After
    fun tearDown() {
        for (p in app.inbox.all()) app.inbox.remove(p.id, "test")
        val s = hadSession
        if (s != null) app.accounts.adopt(s) else app.accounts.clearLocal()
    }

    private fun push(type: String, request: String, owner: String, requester: String = UUID.randomUUID().toString(),
                     sid: String = Sessions.newSid(), share: String? = UUID.randomUUID().toString()): String? {
        val data = HashMap<String, String>()
        data["type"] = type
        data["request"] = request
        data["owner"] = owner
        data["requester"] = requester
        data["sid"] = sid
        if (share != null) data["share"] = share
        return RequestReceiver.handle(app, context, data)
    }

    private fun notificationPosted(): Boolean {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        return nm.activeNotifications.any { it.id == RequestInbox.NOTIFICATION_ID }
    }

    @Test
    fun droppedPushes() {
        val me = TestUsers.a.userId
        assertEquals("other account", push("view_request", UUID.randomUUID().toString(), TestUsers.b.userId))
        assertEquals("malformed", push("view_request", "not-a-uuid", me))
        assertEquals("malformed", push("view_request", UUID.randomUUID().toString(), me, sid = "short"))
        assertEquals("malformed", push("view_request", UUID.randomUUID().toString(), me, share = null))
        assertEquals("self", push("view_request", UUID.randomUUID().toString(), me, requester = me))
        assertEquals("unknown type", push("wake", UUID.randomUUID().toString(), me))
        assertEquals("no session", push("view_retry", UUID.randomUUID().toString(), me, share = null))
        assertEquals("other account", RequestReceiver.handle(app, context, mapOf("type" to "new_share", "recipient" to TestUsers.b.userId)))
        assertEquals(0, app.inbox.size)
        app.accounts.clearLocal()
        assertEquals("signed out", push("view_request", UUID.randomUUID().toString(), me))
        app.accounts.adopt(TestUsers.a)
    }

    @Test
    fun takenPushFillsTheInboxAndNotifiesWhileLocked() {
        val me = TestUsers.a.userId
        val request = UUID.randomUUID().toString()
        val sid = Sessions.newSid()
        assertNull(push("view_request", request, me, sid = sid))
        val p = app.inbox.get(request)
        assertNotNull(p)
        assertEquals(sid, p!!.sid)
        assertFalse(p.shown)
        assertEquals(p, app.inbox.nextToShow())
        assertEquals("duplicate", push("view_request", request, me, sid = sid))
        assertEquals(1, app.inbox.size)
        assertFalse(app.canShowApproval())
        Thread.sleep(300)
        assertTrue(notificationPosted())
        // A cancel push removes the entry and the notification.
        assertNull(push("request_cancelled", request, me))
        assertNull(app.inbox.get(request))
        assertTrue(app.inbox.wasCancelled(request))
        assertFalse(app.inbox.wasCancelled(request))
        Thread.sleep(300)
        assertFalse(notificationPosted())
        // Never shown, so the same request may be taken again after the cancel.
        assertNull(push("view_request", request, me, sid = sid))
        app.inbox.remove(request, "test")
    }

    @Test
    fun seenSignaturesAreRefusedOnce() {
        val id = UUID.randomUUID().toString()
        assertFalse(app.inbox.signatureSeen(id, "sig-one"))
        assertTrue(app.inbox.signatureSeen(id, "sig-one"))
        assertFalse(app.inbox.signatureSeen(id, "sig-two"))
        assertFalse(app.inbox.signatureSeen(UUID.randomUUID().toString(), "sig-one"))
    }

    @Test
    fun preparedSessionIsWipedByDenyAndLock() {
        val me = TestUsers.a.userId
        val request = UUID.randomUUID().toString()
        val s = ViewSession(app, request, UUID.randomUUID().toString(), UUID.randomUUID().toString(), ByteArray(32), "someone",
            Sessions.newSid(), "0123456789abcdef0123456789abcdef", System.currentTimeMillis())
        ViewSessions.put(s)
        assertEquals(ViewSession.State.PREPARED, s.state)
        assertFalse(s.isPrepared)
        s.wipeBeforeAllow("denied")
        assertEquals(ViewSession.State.ENDED, s.state)
        assertNull(ViewSessions.get(request))
        assertFalse(s.allow("ABCDEF"))
        val t = ViewSession(app, UUID.randomUUID().toString(), UUID.randomUUID().toString(), me, ByteArray(32), "someone",
            Sessions.newSid(), "0123456789abcdef0123456789abcdef", System.currentTimeMillis())
        ViewSessions.put(t)
        ViewSessions.onVaultLocked()
        assertEquals(ViewSession.State.ENDED, t.state)
        assertNull(ViewSessions.get(t.requestId))
    }
}
