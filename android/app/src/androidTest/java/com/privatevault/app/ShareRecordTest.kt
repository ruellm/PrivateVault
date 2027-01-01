package com.privatevault.app

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

// T2: the named record through JNI and the share record on top of it
// (docs/PHASE5C1_DESIGN.md Section 9): store, load, replace, the 1 MiB cap,
// remove; the record survives a reload, a revoke marked offline stays
// pending in it, and erase removes the file with the vault.
@RunWith(AndroidJUnit4::class)
class ShareRecordTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val dir = File(context.filesDir, "share_record_test_vault")
    private val session = VaultSession(context)
    private val user = "11111111-1111-4111-8111-111111111111"
    private val shareId = "22222222-2222-4222-8222-222222222222"
    private val objectHex = "0123456789abcdef0123456789abcdef"

    @Before
    fun setUp() {
        dir.deleteRecursively()
        assertEquals(NativeBridge.OK, NativeBridge.nativeInit())
        assertEquals(NativeBridge.OK, NativeBridge.nativeVaultCreate(dir.absolutePath))
        session.adopt(Vault.openWithKey(dir, TestKeys.VMK))
    }

    @After
    fun tearDown() {
        session.close()
        dir.deleteRecursively()
    }

    private val vault: Vault get() = session.vault!!

    @Test
    fun recordStoreLoadReplaceRemove() {
        assertNull(vault.recordLoad("notes"))
        vault.recordStore("notes", "first".toByteArray())
        assertTrue(File(dir, "notes.pvo").isFile)
        assertFalse(File(dir, "notes.pvo.partial").exists())
        assertEquals(0, File(dir, "objects").listFiles()!!.size)
        assertArrayEquals("first".toByteArray(), vault.recordLoad("notes"))
        vault.recordStore("notes", "second, longer".toByteArray())
        assertArrayEquals("second, longer".toByteArray(), vault.recordLoad("notes"))
        vault.recordStore("notes", ByteArray(0))
        assertArrayEquals(ByteArray(0), vault.recordLoad("notes"))
        vault.recordRemove("notes")
        assertNull(vault.recordLoad("notes"))
        assertFalse(File(dir, "notes.pvo").exists())
        vault.recordRemove("notes")
    }

    @Test
    fun recordNamesAndCap() {
        for (bad in listOf("", "Notes", "a-b", "identity", "x".repeat(33), "sp ace")) {
            try {
                vault.recordStore(bad, ByteArray(1))
                fail("stored under $bad")
            } catch (e: Vault.CoreException) {
            }
        }
        vault.recordStore("a".repeat(32), ByteArray(1))
        vault.recordStore("ok_1", ByteArray(NativeBridge.RECORD_MAX_BYTES))
        assertEquals(NativeBridge.RECORD_MAX_BYTES, vault.recordLoad("ok_1")!!.size)
        try {
            vault.recordStore("ok_1", ByteArray(NativeBridge.RECORD_MAX_BYTES + 1))
            fail("stored over the cap")
        } catch (e: Vault.CoreException) {
        }
        assertEquals(NativeBridge.RECORD_MAX_BYTES, vault.recordLoad("ok_1")!!.size)
    }

    @Test
    fun shareRecordRoundTripAndOfflineRevoke() {
        val record = ShareRecord(session)
        assertFalse(record.load())
        // Absent reads as loaded and empty; the caller writes the empty record.
        assertTrue(record.isLoaded)
        record.storeEmpty()
        assertTrue(record.isLoaded)
        assertTrue(File(dir, "shares.pvo").isFile)
        val key = ByteArray(32) { it.toByte() }
        record.putContact(user, "someone", key)
        record.addShare(shareId, objectHex, user)
        assertFalse(record.noticeShown())
        record.setNoticeShown()
        // A second instance reads what the first wrote.
        val again = ShareRecord(session)
        assertTrue(again.load())
        val c = again.contact(user)
        assertNotNull(c)
        assertEquals("someone", c!!.handle)
        assertArrayEquals(key, c.key)
        val s = again.share(shareId)
        assertNotNull(s)
        assertEquals(objectHex, s!!.objectHex)
        assertFalse(s.revoked)
        assertTrue(again.noticeShown())
        assertEquals(1, again.sharesOfObject(objectHex).size)
        assertEquals(1, again.sharesTo(user).size)
        assertEquals(shareId, again.findByPrefix("2222")!!.id)
        // Revoked offline: marked and pending until the server is told.
        again.markRevoked(shareId)
        assertEquals(0, again.sharesOfObject(objectHex).size)
        val third = ShareRecord(session)
        assertTrue(third.load())
        assertTrue(third.share(shareId)!!.revoked)
        assertTrue(third.share(shareId)!!.revokePending)
        assertEquals(1, third.pendingRevokes().size)
        third.clearRevokePending(shareId)
        assertEquals(0, third.pendingRevokes().size)
        third.drop()
        assertFalse(third.isLoaded)
        assertNull(third.contact(user))
    }

    @Test
    fun malformedRecordReadsAsAbsent() {
        vault.recordStore(ShareRecord.NAME, "not a record".toByteArray())
        val record = ShareRecord(session)
        assertFalse(record.load())
        val header = "PVSHARE1".toByteArray() + byteArrayOf(9, 0, 0, 0, 0, 0, 0, 0) + "{}".toByteArray()
        vault.recordStore(ShareRecord.NAME, header)
        assertFalse(ShareRecord(session).load())
    }

    @Test
    fun eraseRemovesEveryRecord() {
        vault.recordStore("one", ByteArray(3))
        vault.recordStore("two", ByteArray(3))
        ShareRecord(session).storeEmpty()
        File(dir, "three.pvo.partial").writeBytes(ByteArray(2))
        session.close()
        assertEquals(NativeBridge.OK, NativeBridge.nativeVaultDestroyFiles(dir.absolutePath))
        assertFalse(File(dir, "vault.key").exists())
        assertFalse(File(dir, "one.pvo").exists())
        assertFalse(File(dir, "two.pvo").exists())
        assertFalse(File(dir, "shares.pvo").exists())
        assertFalse(File(dir, "three.pvo.partial").exists())
    }
}
