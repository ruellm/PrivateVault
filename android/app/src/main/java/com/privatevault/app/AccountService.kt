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

// One ICE server entry as the turn-credentials function returns it (Stage 5B,
// docs/PHASE5B_DESIGN.md Section 7). The credential is a one-hour value.
class IceServerSpec(val urls: List<String>, val username: String?, val credential: String?)

// The wake function's answer (Section 8.2).
enum class WakeOutcome { Sent, NoDevice, StaleDevice, RateLimited, NotConfigured, Failed }
// detail: the upstream FCM status when the function answered 502 with one.
class WakeResult(val outcome: WakeOutcome, val status: Int, val detail: Int = 0, val reason: String = "")

interface AccountService {
    fun signInWithGoogleIdToken(idToken: String, rawNonce: String): Session
    fun refresh(session: Session): Session
    fun signOut(session: Session)
    fun ownProfile(session: Session): Profile?
    fun createProfile(session: Session, handle: String, displayName: String, publicKey: ByteArray?): Profile
    fun updateProfile(session: Session, displayName: String?, publicKey: ByteArray?): Profile
    fun handleAvailable(session: Session, handle: String): Boolean
    fun findProfile(session: Session, handle: String): PeerProfile?
    // Stage 5B (docs/PHASE5B_DESIGN.md Sections 7 and 8).
    fun profileById(session: Session, userId: String): PeerProfile?
    fun registerDevice(session: Session, token: String)
    fun removeDevice(session: Session)
    fun turnCredentials(session: Session): List<IceServerSpec>
    fun wake(session: Session, target: String, sid: String): WakeResult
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
