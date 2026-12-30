package com.privatevault.app

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

// T2: the identity key through JNI (docs/PHASE5A_DESIGN.md Section 5):
// created once and reused, signatures verify across a reload, the lock
// wipes the loaded key, the record sits beside vault.key and never under
// objects/, a wrong key and a damaged record fail closed, and the app lock
// controller wipes it on lock. The app vault is replaced by the last test.
@RunWith(AndroidJUnit4::class)
class IdentityKeysTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val dir = File(context.filesDir, "identity_test_vault")
    private val session = VaultSession(context)
    private lateinit var keys: IdentityKeys

    @Before
    fun setUp() {
        dir.deleteRecursively()
        assertEquals(NativeBridge.OK, NativeBridge.nativeInit())
        assertEquals(NativeBridge.OK, NativeBridge.nativeVaultCreate(dir.absolutePath))
        session.adopt(Vault.openWithKey(dir, TestKeys.VMK))
        keys = IdentityKeys(session)
    }

    @After
    fun tearDown() {
        keys.wipe()
        session.close()
        dir.deleteRecursively()
    }

    private fun record() = File(dir, "identity.pvo")

    @Test
    fun createdOnceAndReusedAcrossReload() {
        assertFalse(session.vault!!.identityExists())
        assertFalse(keys.loaded)
        val pk = keys.ensure()
        assertEquals(NativeBridge.IDENTITY_PUBLIC_BYTES, pk.size)
        assertTrue(keys.loaded)
        assertTrue(record().isFile)
        assertFalse(File(dir, "identity.pvo.partial").exists())
        assertEquals(0, File(dir, "objects").listFiles()!!.size)
        assertTrue(session.vault!!.identityExists())
        assertArrayEquals(pk, keys.ensure())

        val msg = "signed by this installation".toByteArray()
        val sig = keys.sign(msg)
        assertTrue(IdentityKeys.verify(pk, msg, sig))
        assertFalse(IdentityKeys.verify(pk, "signed by someone else".toByteArray(), sig))

        // Lock: the key is gone until the next use, which reloads the same one.
        keys.wipe()
        assertFalse(keys.loaded)
        assertEquals(null, keys.publicKeyOrNull())
        assertArrayEquals(pk, keys.ensure())
        assertTrue(IdentityKeys.verify(pk, msg, keys.sign(msg)))

        // A new process: a fresh IdentityKeys over the same vault.
        val again = IdentityKeys(session)
        assertArrayEquals(pk, again.ensure())
        again.wipe()

        // A vault created from scratch gets a different key.
        keys.wipe()
        session.close()
        dir.deleteRecursively()
        assertEquals(NativeBridge.OK, NativeBridge.nativeVaultCreate(dir.absolutePath))
        session.adopt(Vault.openWithKey(dir, TestKeys.VMK))
        assertFalse(keys.ensure().contentEquals(pk))
    }

    @Test
    fun failsClosedWithoutVaultOrUnderWrongKey() {
        val pk = keys.ensure()
        keys.wipe()
        session.close()
        try {
            keys.ensure()
            fail("ensure without a vault")
        } catch (e: IllegalStateException) {
        }
        // The same files under another VMK: the record does not open.
        session.adopt(Vault.openWithKey(dir, TestKeys.OTHER_VMK))
        try {
            keys.ensure()
            fail("ensure under a wrong key")
        } catch (e: Vault.CoreException) {
            assertTrue(e.code == NativeBridge.ERR_WRONG_VMK || e.code == NativeBridge.ERR_AUTH_FAILED)
        }
        assertFalse(keys.loaded)
        // A damaged record under the right key fails authentication.
        session.close()
        val bytes = record().readBytes()
        bytes[bytes.size - 1] = (bytes[bytes.size - 1].toInt() xor 1).toByte()
        record().writeBytes(bytes)
        session.adopt(Vault.openWithKey(dir, TestKeys.VMK))
        try {
            keys.ensure()
            fail("ensure over a damaged record")
        } catch (e: Vault.CoreException) {
            assertEquals(NativeBridge.ERR_AUTH_FAILED, e.code)
        }
        assertNotEquals(0, pk.size)
    }

    @Test
    fun fingerprintIsStableAndShort() {
        val pk = keys.ensure()
        val f = IdentityKeys.fingerprint(pk)
        assertEquals(19, f.length)
        assertEquals(f, IdentityKeys.fingerprint(pk.copyOf()))
        assertEquals("no key", IdentityKeys.fingerprint(null))
    }

    // The app lock controller: unlock loads nothing by itself, a use loads the
    // key, lock wipes it, the next unlock reloads the same key. Uses the app
    // vault with short KDF parameters, like LockTest.
    @Test
    fun appLockWipesTheKey() {
        keys.wipe()
        session.close()
        val app = PvApp.of(context)
        val lock = app.lock
        val pin = "246810".toByteArray(Charsets.US_ASCII)
        lock.testHooks.kdfOverride = 2L to (64L shl 20)
        try {
            if (lock.state == LockState.UNLOCKED) lock.lock("test")
            lock.erase()
            assertTrue(lock.setup(pin) is LockController.Result.Ok)
            assertFalse(app.identityKeys.loaded)
            val pk = app.identityKeys.ensure()
            assertTrue(app.identityKeys.loaded)
            lock.lock("test")
            assertFalse(app.identityKeys.loaded)
            assertTrue(lock.unlock(pin) is LockController.Result.Ok)
            assertFalse(app.identityKeys.loaded)
            assertArrayEquals(pk, app.identityKeys.ensure())
            // Erase removes the record; a new vault gets a new key.
            lock.lock("test")
            lock.erase()
            assertFalse(File(lock.dir, "identity.pvo").exists())
            assertTrue(lock.setup(pin) is LockController.Result.Ok)
            assertFalse(app.identityKeys.ensure().contentEquals(pk))
            lock.lock("test")
            lock.erase()
        } finally {
            lock.testHooks.kdfOverride = null
            if (lock.state == LockState.UNLOCKED) lock.lock("test")
            // The lock left the capture session closing; later tests build
            // their vaults without an unlock, so resume it, as AudioCaptureTest does.
            app.captureSession.resume()
        }
    }
}
