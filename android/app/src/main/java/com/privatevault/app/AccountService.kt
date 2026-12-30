package com.privatevault.app

// The one interface between the app and the account server (Stage 5A,
// docs/PHASE5A_DESIGN.md Section 4.1). Every method blocks and may throw
// AccountException. Nothing here holds a reference to the vault.

// Supabase session: the bearer token, the refresh token, when the bearer
// expires (wall clock, ms), and the user id.
class Session(val accessToken: String, val refreshToken: String, val expiresAtMs: Long, val userId: String) {
    fun expiresWithin(ms: Long): Boolean = System.currentTimeMillis() + ms >= expiresAtMs
}

// The caller's own profile row.
class Profile(
    val userId: String,
    val handle: String,
    val displayName: String,
    val identityPublicKey: ByteArray?,
    val keyUpdatedAt: String?,
    val plan: String,
    val createdAt: String
)

// What another user may see of a profile.
class PeerProfile(
    val userId: String,
    val handle: String,
    val displayName: String,
    val identityPublicKey: ByteArray?,
    val keyUpdatedAt: String?
)

class AccountException(val kind: Kind, val code: String?, message: String) : Exception(message) {
    enum class Kind { NotConfigured, Offline, Unauthorized, Conflict, Rejected, Unavailable, Protocol }
}

interface AccountService {
    fun signInWithGoogleIdToken(idToken: String, rawNonce: String): Session
    fun refresh(session: Session): Session
    fun signOut(session: Session)
    fun ownProfile(session: Session): Profile?
    fun createProfile(session: Session, handle: String, displayName: String, publicKey: ByteArray?): Profile
    fun updateProfile(session: Session, displayName: String?, publicKey: ByteArray?): Profile
    fun handleAvailable(session: Session, handle: String): Boolean
    fun findProfile(session: Session, handle: String): PeerProfile?
}

// Handle rules of the schema, checked here before a request and enforced by
// the database (docs/PHASE5A_DESIGN.md Section 6).
object Handles {
    private val pattern = Regex("^[a-z0-9_]{3,20}$")
    val reserved = setOf("admin", "support", "privatevault", "official", "help")

    fun normalize(input: String): String = input.trim().removePrefix("@").lowercase()

    fun wellFormed(handle: String): Boolean = pattern.matches(handle)

    fun allowed(handle: String): Boolean = wellFormed(handle) && handle !in reserved
}
