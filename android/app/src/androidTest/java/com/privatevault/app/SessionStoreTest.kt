package com.privatevault.app

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

// T2: the session file (D-055): round trip, the plaintext is not on disk,
// a damaged file and a missing file read as signed out and the damaged one
// is removed, destroy removes the Keystore key. Synthetic token strings.
@RunWith(AndroidJUnit4::class)
class SessionStoreTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val store = SessionStore(context)

    @Before
    fun setUp() {
        store.destroy()
    }

    @After
    fun tearDown() {
        store.destroy()
    }

    @Test
    fun roundTripAndFailClosed() {
        assertNull(store.load())
        val s = Session("test-access-token-0001", "test-refresh-token-0001", 1_900_000_000_000L, "00000000-0000-0000-0000-000000000001")
        store.save(s)
        assertTrue(store.file.isFile)
        val raw = String(store.file.readBytes(), Charsets.ISO_8859_1)
        assertFalse(raw.contains("test-access-token"))
        assertFalse(raw.contains("test-refresh-token"))
        val back = store.load()!!
        assertEquals(s.accessToken, back.accessToken)
        assertEquals(s.refreshToken, back.refreshToken)
        assertEquals(s.expiresAtMs, back.expiresAtMs)
        assertEquals(s.userId, back.userId)

        // A second save replaces the first.
        store.save(Session("a2", "r2", 1L, "u2"))
        assertEquals("r2", store.load()!!.refreshToken)

        // One flipped byte: signed out, file gone.
        val bytes = store.file.readBytes()
        bytes[bytes.size - 1] = (bytes[bytes.size - 1].toInt() xor 1).toByte()
        store.file.writeBytes(bytes)
        assertNull(store.load())
        assertFalse(store.file.exists())

        // Garbage of the right size: signed out, file gone.
        store.file.parentFile!!.mkdirs()
        store.file.writeBytes(ByteArray(64))
        assertNull(store.load())
        assertFalse(store.file.exists())

        store.save(s)
        store.clear()
        assertNull(store.load())
    }
}
