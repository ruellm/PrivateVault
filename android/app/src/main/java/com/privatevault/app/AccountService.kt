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

    // The one-word message of a server function that refused before writing
    // (Stage 5C1, D-090: errcode P0001), or null for any other failure.
    val raisedWord: String? get() = if (code == "P0001") message else null
}

// One ICE server entry as the turn-credentials function returns it (Stage 5B,
// docs/PHASE5B_DESIGN.md Section 7). The credential is a one-hour value.
class IceServerSpec(val urls: List<String>, val username: String?, val credential: String?)

// Stage 5C1 sharing (docs/PHASE5C1_DESIGN.md Section 5.3). Times are the
// server's timestamptz text; Iso.ms turns one into wall clock ms.

class ShareCreated(
    val shareId: String, val recipientId: String, val recipientHandle: String, val recipientKey: ByteArray?,
    val keyUpdatedAt: String?, val contactState: String, val contactNew: Boolean
)

class ContactRow(val otherId: String, val otherHandle: String, val state: String, val requestedByMe: Boolean, val createdAt: String, val updatedAt: String)

class ShareRow(
    val shareId: String, val recipientId: String, val recipientHandle: String, val createdAt: String, val revokedAt: String?,
    val asked: Int, val viewed: Int, val lastRequestAt: String?, val viewingNow: Boolean
)

class SharedWithMe(val shareId: String, val ownerId: String, val ownerHandle: String, val ownerKey: ByteArray?, val keyUpdatedAt: String?, val createdAt: String)

// One view_requests row as my_requests, my_pending_requests and
// request_state return it. request_state has no id column, so id is the
// argument; the requester gets null for viewCode, sid, requestTs and
// requestSig.
class RequestRow(
    val id: String, val shareId: String, val ownerId: String?, val requesterId: String, val requesterHandle: String,
    val requestedAt: String, val deliveredAt: String?, val answeredAt: String?, val sentAt: String?, val openedAt: String?,
    val closedAt: String?, val outcome: String, val repeatCount: Int, val attempts: Int, val pushCount: Int,
    val viewCode: String?, val sid: String?, val requestTs: Long?, val requestSig: String?,
    val closedByOwner: Boolean = false
) {
    companion object {
        const val VIEW_LIMIT_MS = 5L * 60L * 1000L
    }

    // The record label of D-092.
    fun label(): String = when {
        outcome == "viewed" -> "viewed"
        sentAt != null && openedAt == null -> "sent, opening not confirmed"
        else -> outcome
    }

    // The view length in ms, or null when the row has no opened or closed time.
    fun lengthMs(): Long? {
        if (openedAt == null || closedAt == null) return null
        return Iso.ms(closedAt) - Iso.ms(openedAt)
    }

    // True when the end was written by the server at the 5 minute limit and
    // not by the owner's report (migrations 0005 and 0006, D-101): the view
    // lasted up to 5 minutes and its real end is unknown.
    fun endByLimit(): Boolean = outcome == "viewed" && !closedByOwner && lengthMs() == VIEW_LIMIT_MS
}

class AnswerResult(val status: String, val viewCode: String?, val requesterId: String?, val requesterHandle: String?, val sid: String?)

class ViewCodeRow(val requestId: String, val shareId: String, val requesterHandle: String, val requestedAt: String, val openedAt: String?, val closedAt: String?, val outcome: String)

// The request-view function's answer (Section 6.1): the HTTP status, the
// error word (empty on 200), the request id when the row was written, the
// status word of a cancel, and the retry-after seconds of a 429.
class FunctionResult(val status: Int, val error: String, val requestId: String?, val statusWord: String, val retryAfterS: Int) {
    val ok: Boolean get() = status == 200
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
    // Stage 5B (docs/PHASE5B_DESIGN.md Sections 7 and 8).
    fun profileById(session: Session, userId: String): PeerProfile?
    fun registerDevice(session: Session, token: String)
    fun removeDevice(session: Session)
    fun turnCredentials(session: Session): List<IceServerSpec>

    // Stage 5C1 (docs/PHASE5C1_DESIGN.md Sections 5.3 and 6). A function that
    // refuses before writing throws Rejected with raisedWord set.
    fun createShare(session: Session, handle: String): ShareCreated
    fun answerContact(session: Session, other: String, answer: String): String
    fun myContacts(session: Session): List<ContactRow>
    fun myShares(session: Session): List<ShareRow>
    fun sharedWithMe(session: Session): List<SharedWithMe>
    fun myRequests(session: Session, share: String): List<RequestRow>
    fun myPendingRequests(session: Session): List<RequestRow>
    fun requestState(session: Session, request: String): RequestRow?
    fun findViewCode(session: Session, code: String): ViewCodeRow?
    fun revokeShare(session: Session, share: String): Int
    fun revokeAllShares(session: Session): Int
    fun reportReceipt(session: Session, request: String): String
    fun answerRequest(session: Session, request: String, answer: String): AnswerResult
    fun cancelRequest(session: Session, request: String): String
    fun reportSent(session: Session, request: String): String
    fun reportOpened(session: Session, request: String): String
    fun reportClosed(session: Session, request: String, word: String): String
    // request-view actions. ts is the wall clock in ms, sig the base64 pv-req-1 signature.
    fun viewRequest(session: Session, share: String, sid: String, ts: Long, sig: String): FunctionResult
    fun viewRepush(session: Session, request: String): FunctionResult
    fun viewRetry(session: Session, request: String, sid: String): FunctionResult
    fun viewCancel(session: Session, request: String): FunctionResult
    fun viewShared(session: Session, share: String): FunctionResult
}

// Server time text ("2026-12-31T19:35:17.438+00:00") to wall clock ms.
object Iso {
    fun ms(text: String?): Long {
        if (text.isNullOrEmpty()) return 0L
        return try {
            java.time.OffsetDateTime.parse(text).toInstant().toEpochMilli()
        } catch (e: java.time.format.DateTimeParseException) {
            0L
        }
    }

    // Local date and time for the record screens.
    fun local(text: String?): String {
        val t = ms(text)
        if (t == 0L) return ""
        return java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.US).format(java.util.Date(t))
    }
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
