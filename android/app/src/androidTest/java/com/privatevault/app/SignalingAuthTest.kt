package com.privatevault.app

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

// T2 against the real project: the Realtime policies of 0004_sharing.sql
// (docs/PHASE5C1_DESIGN.md Section 7.1). Private channels only; the topic
// names a view request the caller is part of. Logs carry status words only.
@RunWith(AndroidJUnit4::class)
class SignalingAuthTest {
    private lateinit var signaling: RealtimeSignalingService
    private lateinit var requestId: String

    private class Inbox : SignalingListener {
        val messages = LinkedBlockingQueue<JSONObject>()
        val closed = LinkedBlockingQueue<String>()
        override fun onMessage(message: JSONObject) { messages.add(message) }
        override fun onClosed(reason: String) { closed.add(reason) }
    }

    @Before
    fun setUp() {
        ShareTestSupport.ensureProfiles()
        ShareTestSupport.clearDevices()
        signaling = RealtimeSignalingService(BuildConfig.SUPABASE_URL, BuildConfig.SUPABASE_ANON_KEY)
        val share = ShareTestSupport.freshShare(TestUsers.a, TestUsers.b)
        val r = ShareTestSupport.request(TestUsers.b, share.shareId)
        assertNotNull(r.error, r.requestId)
        requestId = r.requestId!!
    }

    @Test
    fun viewTopicIsLowercase() {
        assertEquals("view:abc-def", Topics.view("ABC-DEF"))
    }

    @Test
    fun ownerAndRequesterJoinAndABroadcastArrives() {
        val topic = Topics.view(requestId)
        val inA = Inbox(); val inB = Inbox()
        val chA = signaling.join(TestUsers.a, topic, inA)
        try {
            val chB = signaling.join(TestUsers.b, topic, inB)
            try {
                val sent = JSONObject().put("type", "probe").put("n", 1)
                assertTrue("send not acknowledged", chB.send(sent))
                val got = inA.messages.poll(10, TimeUnit.SECONDS)
                assertNotNull("nothing reached A", got)
                assertEquals("probe", got!!.getString("type"))
                // self is off: B does not get its own message.
                assertEquals(null, inB.messages.poll(2, TimeUnit.SECONDS))
            } finally {
                chB.leave()
            }
        } finally {
            chA.leave()
        }
        assertTrue(inA.closed.isEmpty() || inA.closed.peek().startsWith("socket closed"))
    }

    private fun refused(session: Session, topic: String, what: String) {
        try {
            signaling.join(session, topic, Inbox()).leave()
            fail("joined $what")
        } catch (e: SignalingException) {
            assertTrue(e.kind.name, e.kind == SignalingException.Kind.NotAllowed || e.kind == SignalingException.Kind.Unauthorized)
        }
    }

    @Test
    fun outsidersAndOtherTopicsAreRefused() {
        refused(TestUsers.a, Topics.view(UUID.randomUUID().toString()), "a request that does not exist")
        refused(TestUsers.a, "view:junk", "a malformed view topic")
        refused(TestUsers.a, "pair:" + TestUsers.a.userId + ":" + TestUsers.b.userId, "the 5B pair topic")
        refused(TestUsers.a, Topics.view(requestId) + ":x", "a topic with a tail")
        TestUsers.c?.let { refused(it, Topics.view(requestId), "as the outsider") }
    }

    @Test
    fun deniedRequestTopicIsRefused() {
        assertEquals("denied", ShareTestSupport.service.answerRequest(TestUsers.a, requestId, "denied").status)
        refused(TestUsers.b, Topics.view(requestId), "the topic of a denied request")
    }

    @Test
    fun publishableKeyAloneIsRefused() {
        val topic = Topics.view(requestId)
        val anon = Session(BuildConfig.SUPABASE_ANON_KEY, "", Long.MAX_VALUE, TestUsers.a.userId)
        refused(anon, topic, "with the publishable key as the token")
        val empty = Session("", "", Long.MAX_VALUE, TestUsers.a.userId)
        try {
            signaling.join(empty, topic, Inbox()).leave()
            fail("joined with no token")
        } catch (e: SignalingException) {
            assertTrue(e.kind.name, e.kind != SignalingException.Kind.NotConfigured)
        }
    }
}
