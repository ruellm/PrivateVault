package com.privatevault.app

import org.json.JSONObject

// The session key of one approved view (docs/PHASE5C1_DESIGN.md Section
// 8.4): a fresh Ed25519 pair in guarded native memory, certified by the
// identity key for one request id for 10 minutes while the vault is open.
// After that the vault is not needed to sign. wipe() frees the secret.
class SessionSigner(private val handle: Long, override val publicKey: ByteArray, override val cert: JSONObject) : MessageSigner {
    @Volatile private var freed = false

    override fun sign(message: ByteArray): ByteArray {
        if (freed) throw IllegalStateException("session key wiped")
        val sig = ByteArray(NativeBridge.IDENTITY_SIGNATURE_BYTES)
        val rc = NativeBridge.nativeIdentitySign(handle, message, sig)
        if (rc != NativeBridge.OK) throw Vault.CoreException(rc, "session sign")
        return sig
    }

    val expiresMs: Long get() = cert.optLong("expires", 0)

    fun wipe() {
        if (freed) return
        freed = true
        NativeBridge.nativeIdentityFree(handle)
    }
}

object SessionKeys {
    const val LIFETIME_MS = 10L * 60L * 1000L

    // Needs the vault open (the identity key signs the certificate). Throws
    // IllegalStateException when it is not.
    fun issue(app: PvApp, requestId: String): SessionSigner {
        val session = app.accounts.session ?: throw IllegalStateException("signed out")
        val pub = ByteArray(NativeBridge.IDENTITY_PUBLIC_BYTES)
        val out = LongArray(1)
        val rc = NativeBridge.nativeSessionKeypair(pub, out)
        if (rc != NativeBridge.OK) throw Vault.CoreException(rc, "session keypair")
        val now = System.currentTimeMillis()
        try {
            val cert = SignedMessages.buildCert(IdentitySigner(app.identityKeys), session.userId, pub, now, now + LIFETIME_MS, requestId)
            return SessionSigner(out[0], pub, cert)
        } catch (e: Exception) {
            NativeBridge.nativeIdentityFree(out[0])
            throw e
        }
    }
}
