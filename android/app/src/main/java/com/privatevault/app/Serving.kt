package com.privatevault.app

import android.app.ForegroundServiceStartNotAllowedException
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage

// The owner's side of a push (Stage 5C1, docs/PHASE5C1_DESIGN.md Sections
// 8.1 and 8.5): the FCM handler that fills the inbox, and the foreground
// service that runs an approved view session. Logs carry priorities, reason
// words and id prefixes; never the data.

class RequestReceiver : FirebaseMessagingService() {

    companion object {
        const val TAG = "PrivateVault"
        private val UUID = Regex("^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$")
        private val SID = Regex("^[0-9a-f]{32}$")

        // The validation of 8.1, shared with the test. Returns a reason word
        // when the message is dropped, null when it was taken.
        fun handle(app: PvApp, context: Context, data: Map<String, String>): String? {
            val type = data["type"] ?: ""
            val session = app.accounts.session ?: return "signed out"
            val me = session.userId.lowercase()
            when (type) {
                "view_request", "view_retry", "request_cancelled" -> {
                    val request = (data["request"] ?: "").lowercase()
                    val owner = (data["owner"] ?: "").lowercase()
                    if (!UUID.matches(request) || !UUID.matches(owner)) return "malformed"
                    if (owner != me) return "other account"
                    if (type == "request_cancelled") {
                        app.inbox.onCancelled(request)
                        return null
                    }
                    val requester = (data["requester"] ?: "").lowercase()
                    val sid = (data["sid"] ?: "").lowercase()
                    if (!UUID.matches(requester) || !SID.matches(sid)) return "malformed"
                    if (requester == me) return "self"
                    if (type == "view_retry") {
                        val s = ViewSessions.get(request)
                        if (s == null || !s.retryable()) {
                            Log.i(TAG, "push: retry for ${request.take(8)} has no session")
                            // The recipient learns owner_unavailable from its retry timing out.
                            return "no session"
                        }
                        s.retry(sid)
                        ServeService.start(context, request)
                        return null
                    }
                    val share = (data["share"] ?: "").lowercase()
                    if (!UUID.matches(share)) return "malformed"
                    return app.inbox.onPush(request, share, requester, sid, context)
                }
                "new_share" -> {
                    val recipient = (data["recipient"] ?: "").lowercase()
                    if (recipient != me) return "other account"
                    app.onNewShare(context)
                    return null
                }
                else -> return "unknown type"
            }
        }
    }

    override fun onNewToken(token: String) {
        PvApp.of(this).devices.onNewToken(token)
    }

    override fun onMessageReceived(message: RemoteMessage) {
        val received = System.currentTimeMillis()
        val age = if (message.sentTime > 0) received - message.sentTime else -1
        val type = message.data["type"] ?: ""
        Log.i(TAG, "push: priority ${message.priority} original ${message.originalPriority} age $age ms type ${type.take(20)}")
        val dropped = handle(PvApp.of(this), this, message.data)
        if (dropped != null) Log.i(TAG, "push: dropped ($dropped)")
    }
}

class ServeService : Service() {

    companion object {
        const val TAG = "PrivateVault"
        const val CHANNEL_ID = "connections"
        const val NOTIFICATION_ID = 5801
        const val WAKE_LOCK_MS = 90_000L
        const val VIEW_WAKE_LOCK_MS = 6L * 60L * 1000L
        private const val EXTRA_REQUEST = "request"

        @Volatile private var runningFor: String? = null

        // Starts the service for one session (after Allow, or for a retry).
        // When the foreground start is refused the session runs on a plain
        // thread without the wake lock.
        fun start(context: Context, requestId: String) {
            if (runningFor == requestId) return
            val intent = Intent(context, ServeService::class.java).putExtra(EXTRA_REQUEST, requestId)
            try {
                context.startForegroundService(intent)
            } catch (e: Exception) {
                Log.i(TAG, "serve: startForegroundService ${e.javaClass.simpleName}, inline")
                runInline(context, requestId)
            }
        }

        private fun runInline(context: Context, requestId: String) {
            val s = ViewSessions.get(requestId) ?: return
            runningFor = requestId
            Thread({
                try { s.serve() } finally { if (runningFor == requestId) runningFor = null }
            }, "pv-serve").start()
        }

        fun ensureChannel(context: Context) {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (nm.getNotificationChannel(CHANNEL_ID) == null) {
                nm.createNotificationChannel(NotificationChannel(CHANNEL_ID, "Connections", NotificationManager.IMPORTANCE_LOW))
            }
        }
    }

    private var wakeLock: PowerManager.WakeLock? = null
    @Volatile private var running = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "PrivateVault:serve").also { it.acquire(WAKE_LOCK_MS) }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val requestId = intent?.getStringExtra(EXTRA_REQUEST)
        if (requestId == null || running) {
            if (requestId != null) Log.i(TAG, "serve: busy, ${requestId.take(8)} ${if (runningFor == requestId) "already running" else "dropped"}")
            if (!running) stopSelf()
            return START_NOT_STICKY
        }
        val session = ViewSessions.get(requestId)
        if (session == null) {
            Log.i(TAG, "serve: no session for ${requestId.take(8)}")
            stopSelf()
            return START_NOT_STICKY
        }
        ensureChannel(this)
        val notification = Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("PrivateVault is sharing a view")
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setOngoing(true)
            .build()
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        } catch (e: Exception) {
            val refused = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && e is ForegroundServiceStartNotAllowedException
            Log.i(TAG, "serve: startForeground ${e.javaClass.simpleName}${if (refused) " (not allowed)" else ""}, inline")
            stopSelf()
            runInline(this, requestId)
            return START_NOT_STICKY
        }
        running = true
        runningFor = requestId
        session.wakeLockExtender = {
            wakeLock?.let { if (it.isHeld) it.release() }
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "PrivateVault:view").also { it.acquire(VIEW_WAKE_LOCK_MS) }
        }
        Thread({
            try {
                session.serve()
            } catch (e: Exception) {
                Log.i(TAG, "serve: ${e.javaClass.simpleName}")
            } finally {
                running = false
                if (runningFor == requestId) runningFor = null
                stopSelf()
            }
        }, "pv-serve").start()
        return START_NOT_STICKY
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        Log.i(TAG, "serve: foreground time limit, stopping")
        runningFor?.let { ViewSessions.get(it)?.cancel("stopped") }
        stopSelf()
    }

    override fun onDestroy() {
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
        super.onDestroy()
    }
}
