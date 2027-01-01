package com.privatevault.app

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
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

// T2: two PeerSessions in one process (docs/PHASE5B_DESIGN.md Section 4),
// signaling handed across in memory, STUN only. The 5 MB payload arrives
// and its hash matches; a flipped byte in the announced hash is reported as
// hash_mismatch, the word the viewer uses.
@RunWith(AndroidJUnit4::class)
class LoopbackChannelTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val log = ArrayList<String>()

    private fun say(line: String) { synchronized(log) { log.add(line) }; android.util.Log.i("PrivateVaultTest", line) }

    // The in-memory signaling: each side's callbacks feed the other session
    // from one relay thread, as the app does through its queue. Calling the
    // other peer connection from inside a WebRTC callback would deadlock
    // both signaling threads.
    private class Side(val name: String, private val relay: java.util.concurrent.ExecutorService) : PeerSession.Events {
        @Volatile var other: PeerSession? = null
        val open = CountDownLatch(1)
        val closed = CountDownLatch(1)
        val iceFailed = CountDownLatch(1)
        val done = LinkedBlockingQueue<Pair<Long, String>>()
        val pendingCandidates = ArrayList<IceCandidate>()
        @Volatile var offer: String? = null
        @Volatile var answer: String? = null

        override fun onLocalDescription(sdp: SessionDescription) {
            if (sdp.type == SessionDescription.Type.OFFER) { offer = sdp.description; relay.execute { other!!.answer(sdp.description) } }
            else { answer = sdp.description; relay.execute { other!!.acceptAnswer(sdp.description) } }
        }
        override fun onLocalCandidate(c: IceCandidate) { relay.execute { other!!.addRemoteCandidate(c) } }
        override fun onChannelOpen() { open.countDown() }
        override fun onChannelClosed() { closed.countDown() }
        override fun onIceFailed() { iceFailed.countDown() }
        override fun onPayloadComplete(size: Long, sha256Hex: String) { done.add(size to sha256Hex) }
        override fun onControl(text: String) { controls.add(text) }
        override fun onIceDisconnected(disconnected: Boolean) {}
        val controls = LinkedBlockingQueue<String>()
    }

    private fun transfer(size: Int, flipAnnouncedHash: Boolean): String {
        val relay = Executors.newSingleThreadExecutor { r -> Thread(r, "test-relay") }
        val viewerSide = Side("viewer", relay)
        val ownerSide = Side("owner", relay)
        val viewer = PeerSession(context, emptyList(), false, viewerSide) { say("viewer $it") }
        val owner = PeerSession(context, emptyList(), false, ownerSide) { say("owner $it") }
        viewerSide.other = owner
        ownerSide.other = viewer
        try {
            val payload = ByteArray(size).also { SecureRandom().nextBytes(it) }
            var announced = Sessions.sha256Hex(payload)
            if (flipAnnouncedHash) announced = (if (announced[0] == 'a') "b" else "a") + announced.substring(1)
            val t0 = System.currentTimeMillis()
            viewer.expect(size.toLong())
            viewer.offer()
            assertTrue("channel did not open on the viewer", viewerSide.open.await(20, TimeUnit.SECONDS))
            assertTrue("channel did not open on the owner", ownerSide.open.await(20, TimeUnit.SECONDS))
            val openMs = System.currentTimeMillis() - t0
            val stalls = owner.send(payload)
            assertTrue("send failed", stalls >= 0)
            assertTrue("send queue did not drain", owner.drain(60_000))
            val got = viewerSide.done.poll(60, TimeUnit.SECONDS)
            assertNotNull("payload did not complete", got)
            val totalMs = System.currentTimeMillis() - t0
            say("loopback: $size bytes, channel open $openMs ms, total $totalMs ms, $stalls stalls, path ${viewer.path()}")
            assertEquals(size.toLong(), got!!.first)
            return if (got.second.equals(announced, ignoreCase = true)) "ok" else "hash_mismatch"
        } finally {
            relay.shutdownNow()
            viewer.close()
            owner.close()
        }
    }

    @Test
    fun fiveMegabytesArriveAndVerify() {
        assertEquals("ok", transfer(5 shl 20, flipAnnouncedHash = false))
    }

    @Test
    fun flippedAnnouncedHashIsAMismatch() {
        assertEquals("hash_mismatch", transfer(256 shl 10, flipAnnouncedHash = true))
    }

    @Test
    fun emptyPayloadCompletesAtOnce() {
        val relay = Executors.newSingleThreadExecutor()
        val side = Side("viewer", relay)
        val p = PeerSession(context, emptyList(), false, side) { say("viewer $it") }
        try {
            p.expect(0)
            val got = side.done.poll(2, TimeUnit.SECONDS)
            assertNotNull(got)
            assertEquals(0L, got!!.first)
            assertNotEquals("", got.second)
        } finally {
            relay.shutdownNow()
            p.close()
        }
    }
}
