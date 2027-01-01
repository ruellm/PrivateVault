package com.privatevault.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.util.Log
import java.util.concurrent.Executors

// The pending requests the owner's process knows of (docs/PHASE5C1_DESIGN.md
// Section 8.1, D-087): from pushes and from my_pending_requests at every
// unlock. Holds the sid of each, the signatures already shown (D-077), and
// posts the notification when no screen can show the request. Logs carry
// id prefixes and reason words.
class RequestInbox(private val app: PvApp) {

    companion object {
        const val TAG = "PrivateVault"
        const val CHANNEL_ID = "requests"
        const val NOTIFICATION_ID = 5802
    }

    class Pending(
        val id: String, val shareId: String, val requesterId: String, @Volatile var sid: String,
        // From the server row when fetched; null for a push until the row is read.
        @Volatile var row: RequestRow?,
        // Wall time the push arrived; -1 for a row found by fetch.
        val receivedAtMs: Long = -1L
    ) {
        @Volatile var receiptDoneMs = -1L
        @Volatile var shown = false
    }

    interface Listener {
        // Something arrived or left; on the main thread.
        fun onInboxChanged()
    }

    private val gate = Any()
    private val pending = LinkedHashMap<String, Pending>()
    // Signatures already shown on this install, and request ids shown.
    private val seenSignatures = HashSet<String>()
    private val shownIds = HashSet<String>()
    private val listeners = ArrayList<Listener>()
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "pv-inbox") }
    // Cancelled while the screen is open: the approval screen checks it.
    private val cancelled = HashSet<String>()

    fun addListener(l: Listener) = synchronized(gate) { listeners.add(l) }
    fun removeListener(l: Listener) = synchronized(gate) { listeners.remove(l) }

    private fun changed() {
        val copy = synchronized(gate) { ArrayList(listeners) }
        main.post { for (l in copy) l.onInboxChanged() }
    }

    fun all(): List<Pending> = synchronized(gate) { pending.values.toList() }
    fun get(id: String): Pending? = synchronized(gate) { pending[id] }
    val size: Int get() = synchronized(gate) { pending.size }

    // The oldest request not yet on a screen.
    fun nextToShow(): Pending? = synchronized(gate) { pending.values.firstOrNull { !it.shown } }

    fun wasCancelled(id: String): Boolean = synchronized(gate) { cancelled.remove(id) }

    // D-077: a signature is shown once per install.
    fun signatureSeen(id: String, sig: String): Boolean = synchronized(gate) { !seenSignatures.add("$id:$sig") }
    fun markShown(id: String) = synchronized(gate) { shownIds.add(id); pending[id]?.shown = true }

    // Push arrival and receipt times of a pending request, for the session timings.
    fun timesOf(id: String): Pair<Long, Long>? = synchronized(gate) { pending[id]?.let { it.receivedAtMs to it.receiptDoneMs } }

    // A view_request push (8.1). Returns a reason word when dropped.
    fun onPush(id: String, shareId: String, requesterId: String, sid: String, context: Context): String? {
        synchronized(gate) {
            if (pending.containsKey(id) || shownIds.contains(id)) return "duplicate"
            pending[id] = Pending(id, shareId, requesterId, sid, null, System.currentTimeMillis())
        }
        worker.execute {
            try {
                val w = app.accounts.withSession { app.accountService.reportReceipt(it, id) }
                Log.i(TAG, "inbox: receipt ${id.take(8)} $w")
                val now = System.currentTimeMillis()
                synchronized(gate) { pending[id]?.receiptDoneMs = now }
                ViewSessions.get(id)?.noteReceiptAt(now)
                if (w == "not_pending") remove(id, "not pending")
            } catch (e: Exception) {
                Log.i(TAG, "inbox: receipt ${id.take(8)} failed (${e.javaClass.simpleName})")
            }
        }
        if (!app.canShowApproval()) notify(context)
        changed()
        return null
    }

    // A request_cancelled push or a cancel seen by a poll.
    fun onCancelled(id: String) {
        synchronized(gate) {
            if (pending.remove(id) != null || shownIds.contains(id)) cancelled.add(id)
        }
        ViewSessions.get(id)?.cancel("cancelled")
        refreshNotification()
        changed()
    }

    fun remove(id: String, reason: String) {
        synchronized(gate) { pending.remove(id) }
        Log.i(TAG, "inbox: removed ${id.take(8)} ($reason)")
        refreshNotification()
        changed()
    }

    // The requests of a revoked share leave the inbox.
    fun dropShare(shareId: String) {
        val ids = synchronized(gate) { pending.values.filter { it.shareId == shareId }.map { it.id } }
        for (id in ids) remove(id, "share revoked")
    }

    // my_pending_requests, with the sid (8.1). Replaces what pushes told us
    // with the server's rows; requests the server no longer lists go.
    fun fetch() {
        if (!app.accounts.signedIn) return
        val rows = try {
            app.accounts.withSession { app.accountService.myPendingRequests(it) }
        } catch (e: Exception) {
            Log.i(TAG, "inbox: fetch failed (${e.javaClass.simpleName})")
            return
        }
        synchronized(gate) {
            val ids = rows.map { it.id }.toSet()
            for (k in pending.keys.toList()) if (k !in ids) pending.remove(k)
            for (r in rows) {
                val p = pending[r.id]
                if (p == null) pending[r.id] = Pending(r.id, r.shareId, r.requesterId, r.sid ?: "", r).also { it.shown = shownIds.contains(r.id) }
                else { p.row = r; if (r.sid != null) p.sid = r.sid }
            }
        }
        Log.i(TAG, "inbox: ${rows.size} pending")
        refreshNotification()
        changed()
    }

    fun fetchLater() {
        worker.execute { fetch() }
    }

    // The row of one request, from the inbox or the server.
    fun row(id: String): RequestRow? {
        get(id)?.row?.let { return it }
        return try {
            app.accounts.withSession { app.accountService.requestState(it, id) }?.also { r -> get(id)?.row = r }
        } catch (e: Exception) {
            null
        }
    }

    fun ensureChannel(context: Context) {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            nm.createNotificationChannel(NotificationChannel(CHANNEL_ID, "Requests", NotificationManager.IMPORTANCE_HIGH))
        }
    }

    // The notice of 8.1: no handle, no photo; tapping opens the lock screen.
    private fun notify(context: Context) {
        ensureChannel(context)
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val open = PendingIntent.getActivity(
            context, 0, Intent(context, LockActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val n = Notification.Builder(context, CHANNEL_ID)
            .setContentTitle("PrivateVault")
            .setContentText("Someone is asking to view an item")
            .setSmallIcon(android.R.drawable.stat_notify_more)
            .setContentIntent(open)
            .setAutoCancel(true)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .build()
        nm.notify(NOTIFICATION_ID, n)
        Log.i(TAG, "inbox: notification posted")
    }

    // Removed when nothing is pending.
    fun refreshNotification() {
        if (size == 0) (app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).cancel(NOTIFICATION_ID)
    }
}
