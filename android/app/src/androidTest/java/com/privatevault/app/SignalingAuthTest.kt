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

// T2 against the real project: the Realtime policies of 0003_signaling.sql
// (docs/PHASE5B_DESIGN.md Section 5). Private channels only; the topic must
// name the caller. Logs carry status words only.
@RunWith(AndroidJUnit4::class)
class SignalingAuthTest {
    private lateinit var signaling: RealtimeSignalingService

    private class Inbox : SignalingListener {
        val messages = LinkedBlockingQueue<JSONObject>()
        val closed = LinkedBlockingQueue<String>()
        override fun onMessage(message: JSONObject) { messages.add(message) }
        override fun onClosed(reason: String) { closed.add(reason) }
    }

    @Before
    fun setUp() {
        TestUsers.ensure()
        signaling = RealtimeSignalingService(BuildConfig.SUPABASE_URL, BuildConfig.SUPABASE_ANON_KEY)
    }

    @Test
    fun pairTopicIsSortedAndLowercase() {
        assertEquals("pair:a:b", Topics.pair("B", "a"))
        assertEquals("pair:a:b", Topics.pair("a", "b"))
    }

    @Test
    fun bothUsersJoinTheirPairAndABroadcastArrives() {
        val topic = Topics.pair(TestUsers.a.userId, TestUsers.b.userId)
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

    @Test
    fun topicWithoutTheCallerIsRefused() {
        val topic = Topics.pair(TestUsers.b.userId, UUID.randomUUID().toString())
        try {
            signaling.join(TestUsers.a, topic, Inbox()).leave()
            fail("joined a pair that does not name the caller")
        } catch (e: SignalingException) {
            assertTrue(e.kind.name, e.kind == SignalingException.Kind.NotAllowed || e.kind == SignalingException.Kind.Unauthorized)
        }
    }

    // The policy checks the prefix and that one of the two slots names the
    // caller; pair:<own id> alone passes it, which only the caller can join.
    @Test
    fun otherPrefixIsRefused() {
        try {
            signaling.join(TestUsers.a, "room:" + TestUsers.a.userId + ":" + TestUsers.b.userId, Inbox()).leave()
            fail("joined a topic outside the pair prefix")
        } catch (e: SignalingException) {
            assertTrue(e.kind.name, e.kind == SignalingException.Kind.NotAllowed || e.kind == SignalingException.Kind.Unauthorized)
        }
    }

    @Test
    fun publishableKeyAloneIsRefused() {
        val topic = Topics.pair(TestUsers.a.userId, TestUsers.b.userId)
        val anon = Session(BuildConfig.SUPABASE_ANON_KEY, "", Long.MAX_VALUE, TestUsers.a.userId)
        try {
            signaling.join(anon, topic, Inbox()).leave()
            fail("joined with the publishable key as the token")
        } catch (e: SignalingException) {
            assertTrue(e.kind.name, e.kind == SignalingException.Kind.NotAllowed || e.kind == SignalingException.Kind.Unauthorized)
        }
        val empty = Session("", "", Long.MAX_VALUE, TestUsers.a.userId)
        try {
            signaling.join(empty, topic, Inbox()).leave()
            fail("joined with no token")
        } catch (e: SignalingException) {
            assertTrue(e.kind.name, e.kind != SignalingException.Kind.NotConfigured)
        }
    }
}
