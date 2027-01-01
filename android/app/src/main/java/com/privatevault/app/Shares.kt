package com.privatevault.app

import android.util.Log
import java.util.concurrent.Executors

// Sharing, revoking and blocking from the owner's side (docs/PHASE5C1_DESIGN.md
// Sections 4.1, 4.3 and 8.6). Every change lands in the record first, then
// on the server; a revoke the server has not seen is retried by flush() at
// every unlock and vault screen start. Blocking calls; not for the main
// thread. Logs carry words, counts and id prefixes.
class Shares(private val app: PvApp) {

    companion object {
        const val TAG = "PrivateVault"
        const val MAX_ACTIVE = 500
    }

    private val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "pv-shares") }
    val record: ShareRecord get() = app.shareRecord

    // The refusal words the share screen shows (Section 4.1 step 2).
    class Refused(val word: String) : Exception(word)

    // The profile key differs from the recorded one (Section 8.7): the caller
    // asks before going on with continueWithKey.
    class KeyChanged(val handle: String, val userId: String, val newKey: ByteArray) : Exception("key changed")

    // Step 2 of 4.1: the lookup and the key comparison before create_share.
    // Returns the profile; throws KeyChanged or Refused("not_available").
    fun lookup(handle: String, acceptNewKey: Boolean): PeerProfile {
        val p = app.profiles.find(handle) ?: throw Refused("not_available")
        val key = p.identityPublicKey ?: throw Refused("not_available")
        val known = record.contact(p.userId)
        if (known != null && !known.key.contentEquals(key) && !acceptNewKey) throw KeyChanged(p.handle, p.userId, key)
        return p
    }

    // Steps 2 to 4 of 4.1. Returns the created share; the contact and the
    // share are in the record before the push is asked for.
    fun create(handle: String, objectHex: String, acceptNewKey: Boolean = false): ShareCreated {
        val p = lookup(handle, acceptNewKey)
        val created = try {
            app.accounts.withSession { app.accountService.createShare(it, p.handle) }
        } catch (e: AccountException) {
            e.raisedWord?.let { throw Refused(it) }
            throw e
        }
        val key = created.recipientKey ?: p.identityPublicKey!!
        record.putContact(created.recipientId, created.recipientHandle, key)
        record.addShare(created.shareId, objectHex, created.recipientId)
        Log.i(TAG, "share: created ${created.shareId.take(8)} contact ${created.contactState}${if (created.contactNew) " (new request)" else ""}")
        val push = try {
            app.accounts.withSession { app.accountService.viewShared(it, created.shareId) }
        } catch (e: AccountException) {
            Log.i(TAG, "share: push ${e.kind}")
            null
        }
        if (push != null) Log.i(TAG, "share: push ${if (push.ok) "sent" else push.error}")
        return created
    }

    // 8.6: the record first, the sessions, then the server.
    fun revoke(shareId: String): Boolean {
        record.markRevoked(shareId)
        ViewSessions.stopForShare(shareId, "revoked")
        app.inbox.dropShare(shareId)
        return tellServer(shareId)
    }

    private fun tellServer(shareId: String): Boolean {
        return try {
            val n = app.accounts.withSession { app.accountService.revokeShare(it, shareId) }
            record.clearRevokePending(shareId)
            Log.i(TAG, "share: revoked ${shareId.take(8)}, $n requests ended")
            true
        } catch (e: AccountException) {
            if (e.raisedWord != null) {
                // not_owner: a share that is not ours anymore; nothing to retry.
                record.clearRevokePending(shareId)
                Log.i(TAG, "share: revoke ${shareId.take(8)} ${e.raisedWord}")
                return true
            }
            Log.i(TAG, "share: revoke ${shareId.take(8)} deferred (${e.kind})")
            false
        }
    }

    // Every active share of an object, before the object is deleted.
    fun revokeForObject(objectHex: String): Int {
        val list = record.sharesOfObject(objectHex)
        for (s in list) revoke(s.id)
        return list.size
    }

    // Pending revokes, at unlock and at the vault screen start.
    fun flush() {
        if (!record.isLoaded || !app.accounts.signedIn) return
        for (s in record.pendingRevokes()) tellServer(s.id)
    }

    fun flushLater() {
        worker.execute {
            try { flush() } catch (e: Exception) { Log.i(TAG, "share: flush ${e.javaClass.simpleName}") }
        }
    }

    // A block by this user (D-094): stop, mark, then the server revokes and
    // cancels. Returns the contact word afterwards.
    fun block(userId: String): String {
        ViewSessions.stopForUser(userId, "revoked")
        for (s in record.sharesTo(userId)) {
            record.markRevoked(s.id)
            app.inbox.dropShare(s.id)
        }
        val word = answerContact(userId, "block")
        // The server revoked them in the same call.
        for (s in record.pendingRevokes()) if (s.to == userId) record.clearRevokePending(s.id)
        return word
    }

    fun answerContact(userId: String, answer: String): String = try {
        app.accounts.withSession { app.accountService.answerContact(it, userId, answer) }
    } catch (e: AccountException) {
        e.raisedWord?.let { throw Refused(it) }
        throw e
    }

    // D-093: no record needed. Best effort; the caller goes on either way.
    fun revokeAllBestEffort(reason: String): Int {
        if (!app.accounts.signedIn) return -1
        return try {
            val n = app.accounts.withSession { app.accountService.revokeAllShares(it) }
            Log.i(TAG, "share: revoke_all ($reason) $n")
            n
        } catch (e: Exception) {
            Log.i(TAG, "share: revoke_all ($reason) failed (${e.javaClass.simpleName})")
            -1
        }
    }
}
