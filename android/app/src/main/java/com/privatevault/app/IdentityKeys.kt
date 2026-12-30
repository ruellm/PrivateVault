package com.privatevault.app

import java.security.MessageDigest

// The identity key of this installation (docs/PHASE5A_DESIGN.md Section 5).
// The secret key lives in guarded native memory behind a handle while the
// vault is open and is wiped at every lock; the public key is cached here.
class IdentityKeys(private val vaults: VaultSession) {

    private val gate = Any()
    private var key: Long = 0
    private var publicKey: ByteArray? = null

    val loaded: Boolean get() = synchronized(gate) { key != 0L }

    // The public key, loading or creating the record on first use. Throws
    // IllegalStateException when the vault is not open.
    fun ensure(): ByteArray {
        synchronized(gate) {
            publicKey?.let { if (key != 0L) return it.copyOf() }
            val vault = vaults.vault ?: throw IllegalStateException("vault not open")
            val out = LongArray(1)
            val pk = vault.identityEnsure(out)
            key = out[0]
            publicKey = pk
            return pk.copyOf()
        }
    }

    // The public key if loaded, without touching the vault.
    fun publicKeyOrNull(): ByteArray? = synchronized(gate) { if (key != 0L) publicKey?.copyOf() else null }

    fun sign(message: ByteArray): ByteArray {
        synchronized(gate) {
            ensure()
            val sig = ByteArray(NativeBridge.IDENTITY_SIGNATURE_BYTES)
            val rc = NativeBridge.nativeIdentitySign(key, message, sig)
            if (rc != NativeBridge.OK) throw Vault.CoreException(rc, "identity sign")
            return sig
        }
    }

    // Lock: the secret key is wiped and freed.
    fun wipe() {
        synchronized(gate) {
            if (key != 0L) NativeBridge.nativeIdentityFree(key)
            key = 0
            publicKey = null
        }
    }

    companion object {
        fun verify(publicKey: ByteArray, message: ByteArray, signature: ByteArray): Boolean =
            NativeBridge.nativeIdentityVerify(publicKey, message, signature) == NativeBridge.OK

        // Display form of a public key: the first 8 bytes of its SHA-256 as
        // four groups of four hex characters.
        fun fingerprint(publicKey: ByteArray?): String {
            if (publicKey == null) return "no key"
            val h = MessageDigest.getInstance("SHA-256").digest(publicKey)
            val hex = h.copyOf(8).joinToString("") { "%02x".format(it) }
            return hex.chunked(4).joinToString(" ")
        }
    }
}
