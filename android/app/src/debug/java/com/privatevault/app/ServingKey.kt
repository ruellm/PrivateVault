package com.privatevault.app

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.util.Log
import org.json.JSONException
import org.json.JSONObject
import java.io.File
import java.security.GeneralSecurityException
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

// Debug build only (docs/PHASE5B_DESIGN.md Section 11): a serving key the
// identity key certifies while the vault is open, kept outside the vault
// under a Keystore key so the owner can sign signaling while locked. The
// identity key is used for one signature and never leaves the vault. The
// secret key is in files/debug/serving_key.bin, AES-GCM under the alias
// pv_debug_serving; the certificate beside it is public.
class ServingKeyStoreImpl(private val app: PvApp) : ServingKeyStore {

    companion object {
        const val TAG = "PrivateVault"
        const val ALIAS = "pv_debug_serving"
        const val LIFETIME_MS = 24L * 60L * 60L * 1000L
        private const val PROVIDER = "AndroidKeyStore"
        private const val GCM_TAG_BITS = 128
    }

    private val dir = File(app.filesDir, "debug")
    private val keyFile = File(dir, "serving_key.bin")
    private val certFile = File(dir, "serving_cert.json")
    private val keyStore: KeyStore = KeyStore.getInstance(PROVIDER).apply { load(null) }
    private val gate = Any()
    private var loaded: ServingSigner? = null

    private class ServingSigner(private val handle: Long, override val publicKey: ByteArray, override val cert: JSONObject) : MessageSigner {
        override fun sign(message: ByteArray): ByteArray {
            val sig = ByteArray(NativeBridge.IDENTITY_SIGNATURE_BYTES)
            val rc = NativeBridge.nativeIdentitySign(handle, message, sig)
            if (rc != NativeBridge.OK) throw Vault.CoreException(rc, "serving sign")
            return sig
        }
        fun free() = NativeBridge.nativeIdentityFree(handle)
    }

    private fun key(create: Boolean): SecretKey? {
        (keyStore.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        if (!create) return null
        val spec = KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setKeySize(256)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setRandomizedEncryptionRequired(true)
            .build()
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, PROVIDER).apply { init(spec) }.generateKey()
    }

    override fun issue(): String {
        synchronized(gate) {
            if (app.vaultSession.vault == null) return "vault locked, nothing issued"
            val session = app.accounts.session ?: return "signed out, nothing issued"
            val pub = ByteArray(NativeBridge.IDENTITY_PUBLIC_BYTES)
            val secret = ByteArray(NativeBridge.IDENTITY_SECRET_BYTES)
            try {
                val rc = NativeBridge.nativeIdentityKeypair(pub, secret)
                if (rc != NativeBridge.OK) return "keypair failed ${NativeBridge.errorName(rc)}"
                val now = System.currentTimeMillis()
                val cert = SignedMessages.buildCert(IdentitySigner(app.identityKeys), session.userId, pub, now, now + LIFETIME_MS)
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.ENCRYPT_MODE, key(create = true))
                val sealed = cipher.doFinal(secret)
                dir.mkdirs()
                dropLoaded()
                keyFile.writeBytes(byteArrayOf(1) + cipher.iv + sealed)
                certFile.writeText(cert.toString())
                Log.i(TAG, "serving key: issued")
                return "issued, expires in 24 h"
            } finally {
                secret.fill(0)
            }
        }
    }

    private fun dropLoaded() {
        loaded?.free()
        loaded = null
    }

    private fun readCert(): JSONObject? = try {
        if (certFile.isFile) JSONObject(certFile.readText()) else null
    } catch (e: JSONException) {
        null
    }

    override fun signer(): MessageSigner? {
        synchronized(gate) {
            val cert = readCert() ?: return null
            if (cert.optLong("expires", 0) <= System.currentTimeMillis()) return null
            loaded?.let { return it }
            if (!keyFile.isFile) return null
            val bytes = keyFile.readBytes()
            val secret = try {
                if (bytes.size < 1 + 12 + GCM_TAG_BITS / 8 || bytes[0].toInt() != 1) throw GeneralSecurityException("format")
                val k = key(create = false) ?: throw GeneralSecurityException("no key")
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.DECRYPT_MODE, k, GCMParameterSpec(GCM_TAG_BITS, bytes, 1, 12))
                cipher.doFinal(bytes, 13, bytes.size - 13)
            } catch (e: GeneralSecurityException) {
                Log.i(TAG, "serving key: unreadable")
                return null
            }
            try {
                if (secret.size != NativeBridge.IDENTITY_SECRET_BYTES) return null
                val out = LongArray(1)
                if (NativeBridge.nativeIdentityAdopt(secret, out) != NativeBridge.OK) return null
                val pub = Base64.decode(cert.optString("pub", ""), Base64.DEFAULT)
                val s = ServingSigner(out[0], pub, cert)
                loaded = s
                return s
            } finally {
                secret.fill(0)
            }
        }
    }

    override fun status(): String {
        synchronized(gate) {
            val cert = readCert() ?: return "absent"
            if (!keyFile.isFile) return "certificate without key"
            val left = cert.optLong("expires", 0) - System.currentTimeMillis()
            return if (left <= 0) "expired" else "present, expires in ${(left + 3_599_999) / 3_600_000} h"
        }
    }

    override fun clear(): String {
        synchronized(gate) {
            dropLoaded()
            val had = keyFile.exists() || certFile.exists()
            keyFile.delete()
            certFile.delete()
            if (keyStore.containsAlias(ALIAS)) keyStore.deleteEntry(ALIAS)
            Log.i(TAG, "serving key: cleared")
            return if (had) "cleared" else "none to clear"
        }
    }
}

// Loaded by PvApp through reflection in the debug variant.
@Suppress("unused")
class DebugHooks(app: PvApp) {
    init {
        app.servingKeys = ServingKeyStoreImpl(app)
        app.wakeHook = { context, info -> ShareTrial.onWakeWhileLocked(context, info) }
        app.afterUnlockHook = { context, next -> ShareTrial.afterUnlock(context, next) }
    }
}
