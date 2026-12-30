package com.privatevault.app

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import org.json.JSONException
import org.json.JSONObject
import java.io.File
import java.security.GeneralSecurityException
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

// The Supabase session on disk (D-055): JSON encrypted with AES-GCM under a
// Keystore key, in files/account/session.bin as one version byte, the 12-byte
// IV, and the ciphertext. Anything unreadable counts as signed out and the
// file is removed. The tokens are account credentials, not vault keys.
class SessionStore(context: Context) {

    companion object {
        const val ALIAS = "pv_account_session"
        private const val PROVIDER = "AndroidKeyStore"
        private const val VERSION = 1
        private const val GCM_TAG_BITS = 128
        private const val MAX_BYTES = 64 * 1024
    }

    private val dir = File(context.filesDir, "account")
    val file = File(dir, "session.bin")
    private val keyStore: KeyStore = KeyStore.getInstance(PROVIDER).apply { load(null) }

    private fun key(create: Boolean): SecretKey? {
        (keyStore.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        if (!create) return null
        val spec = KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setKeySize(256)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setRandomizedEncryptionRequired(true)
            .build()
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, PROVIDER)
        generator.init(spec)
        return generator.generateKey()
    }

    @Synchronized
    fun save(session: Session) {
        val json = JSONObject()
            .put("access_token", session.accessToken)
            .put("refresh_token", session.refreshToken)
            .put("expires_at_ms", session.expiresAtMs)
            .put("user_id", session.userId)
            .toString().toByteArray(Charsets.UTF_8)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key(create = true))
        val iv = cipher.iv
        val sealed = cipher.doFinal(json)
        dir.mkdirs()
        val tmp = File(dir, "session.bin.partial")
        tmp.writeBytes(byteArrayOf(VERSION.toByte()) + iv + sealed)
        if (!tmp.renameTo(file)) {
            file.delete()
            if (!tmp.renameTo(file)) throw java.io.IOException("session file rename failed")
        }
        java.util.Arrays.fill(json, 0)
    }

    // The saved session, or null when there is none or it cannot be read.
    @Synchronized
    fun load(): Session? {
        if (!file.isFile) return null
        if (file.length() > MAX_BYTES) {
            clear()
            return null
        }
        val bytes = file.readBytes()
        val plain = try {
            if (bytes.size < 1 + 12 + GCM_TAG_BITS / 8 || bytes[0].toInt() != VERSION) throw GeneralSecurityException("format")
            val k = key(create = false) ?: throw GeneralSecurityException("no key")
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, k, GCMParameterSpec(GCM_TAG_BITS, bytes, 1, 12))
            cipher.doFinal(bytes, 13, bytes.size - 13)
        } catch (e: GeneralSecurityException) {
            clear()
            return null
        }
        return try {
            val o = JSONObject(String(plain, Charsets.UTF_8))
            Session(o.getString("access_token"), o.getString("refresh_token"), o.getLong("expires_at_ms"), o.getString("user_id"))
        } catch (e: JSONException) {
            clear()
            null
        } finally {
            java.util.Arrays.fill(plain, 0)
        }
    }

    @Synchronized
    fun clear() {
        file.delete()
        File(dir, "session.bin.partial").delete()
    }

    // Erase: the file and the Keystore key.
    @Synchronized
    fun destroy() {
        clear()
        if (keyStore.containsAlias(ALIAS)) keyStore.deleteEntry(ALIAS)
    }
}
