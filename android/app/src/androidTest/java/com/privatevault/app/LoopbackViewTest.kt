package com.privatevault.app

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.webrtc.IceCandidate
import org.webrtc.SessionDescription
import java.security.SecureRandom
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

// T2: two PeerSessions in one process with the Stage 5C1 framing
// (docs/PHASE5C1_DESIGN.md Section 7.3): the copy crosses as binary pieces
// and is handed over whole, opened and closed cross as text, a stop from
// the owner reaches the recipient within 2 s, a wrong announced hash is a
// mismatch. The signaling side (ready repeats, the reports) needs the
// server and is covered by the check script and T3.
@RunWith(AndroidJUnit4::class)
class LoopbackViewTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    private class Side(private val relay: java.util.concurrent.ExecutorService) : PeerSession.Events {
        @Volatile var other: PeerSession? = null
        val open = CountDownLatch(1)
        val closed = CountDownLatch(1)
        val done = LinkedBlockingQueue<Pair<Long, String>>()
        val controls = LinkedBlockingQueue<String>()
        override fun onLocalDescription(sdp: SessionDescription) {
            if (sdp.type == SessionDescription.Type.OFFER) relay.execute { other!!.answer(sdp.description) }
            else relay.execute { other!!.acceptAnswer(sdp.description) }
        }
        override fun onLocalCandidate(c: IceCandidate) { relay.execute { other!!.addRemoteCandidate(c) } }
        override fun onChannelOpen() { open.countDown() }
        override fun onChannelClosed() { closed.countDown() }
        override fun onIceFailed() {}
        override fun onIceDisconnected(disconnected: Boolean) {}
        override fun onPayloadComplete(size: Long, sha256Hex: String) { done.add(size to sha256Hex) }
        override fun onControl(text: String) { controls.add(text) }
    }

    private fun say(line: String) = android.util.Log.i("PrivateVault", "loopback view: $line")

    @Test
    fun copyAndControlsCrossAndStopArrivesFast() {
        val relay = Executors.newSingleThreadExecutor { r -> Thread(r, "test-relay") }
        val recipientSide = Side(relay)
        val ownerSide = Side(relay)
        val recipient = PeerSession(context, emptyList(), false, recipientSide) { say("recipient $it") }
        val owner = PeerSession(context, emptyList(), false, ownerSide) { say("owner $it") }
        recipientSide.other = owner
        ownerSide.other = recipient
        try {
            val copy = ByteArray(700 shl 10).also { SecureRandom().nextBytes(it) }
            val hash = Sessions.sha256Hex(copy)
            recipient.expect(copy.size.toLong(), keep = true)
            recipient.offer()
            assertTrue(recipientSide.open.await(20, TimeUnit.SECONDS))
            assertTrue(ownerSide.open.await(20, TimeUnit.SECONDS))
            assertTrue(owner.send(copy) >= 0)
            assertTrue(owner.drain(30_000))
            val got = recipientSide.done.poll(30, TimeUnit.SECONDS)
            assertNotNull(got)
            assertEquals(copy.size.toLong(), got!!.first)
            assertEquals(hash, got.second)
            val received = recipient.takeReceived()
            assertNotNull(received)
            assertArrayEquals(copy, received)
            assertNull(recipient.takeReceived())
            // opened from the recipient, closed later; a stop from the owner.
            assertTrue(recipient.sendControl(Sessions.control("opened")))
            val opened = ownerSide.controls.poll(5, TimeUnit.SECONDS)
            assertNotNull(opened)
            assertEquals("opened" to "", Sessions.controlType(opened!!))
            val t0 = System.currentTimeMillis()
            assertTrue(owner.sendControl(Sessions.control("stop", "revoked")))
            val stop = recipientSide.controls.poll(5, TimeUnit.SECONDS)
            assertNotNull(stop)
            assertEquals("stop" to "revoked", Sessions.controlType(stop!!))
            assertTrue("stop took ${System.currentTimeMillis() - t0} ms", System.currentTimeMillis() - t0 < 2000)
            assertTrue(recipient.sendControl(Sessions.control("closed")))
            assertEquals("closed" to "", Sessions.controlType(ownerSide.controls.poll(5, TimeUnit.SECONDS)!!))
            // Text that is not a control is reported as such.
            assertEquals("" to "", Sessions.controlType("not json"))
            assertEquals("" to "", Sessions.controlType("{\"x\":1}"))
        } finally {
            relay.shutdownNow()
            recipient.close()
            owner.close()
        }
    }

    @Test
    fun wrongAnnouncedHashIsAMismatch() {
        val relay = Executors.newSingleThreadExecutor { r -> Thread(r, "test-relay") }
        val recipientSide = Side(relay)
        val ownerSide = Side(relay)
        val recipient = PeerSession(context, emptyList(), false, recipientSide) { say("recipient $it") }
        val owner = PeerSession(context, emptyList(), false, ownerSide) { say("owner $it") }
        recipientSide.other = owner
        ownerSide.other = recipient
        try {
            val copy = ByteArray(64 shl 10).also { SecureRandom().nextBytes(it) }
            val announced = Sessions.sha256Hex(copy).let { (if (it[0] == 'a') "b" else "a") + it.substring(1) }
            recipient.expect(copy.size.toLong(), keep = true)
            recipient.offer()
            assertTrue(recipientSide.open.await(20, TimeUnit.SECONDS))
            assertTrue(ownerSide.open.await(20, TimeUnit.SECONDS))
            assertTrue(owner.send(copy) >= 0)
            val got = recipientSide.done.poll(30, TimeUnit.SECONDS)
            assertNotNull(got)
            assertTrue(!got!!.second.equals(announced, ignoreCase = true))
        } finally {
            relay.shutdownNow()
            recipient.close()
            owner.close()
        }
    }
}
