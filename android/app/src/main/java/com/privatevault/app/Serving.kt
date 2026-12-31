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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

// The owner's side of a wake (Stage 5B, docs/PHASE5B_DESIGN.md Section 10):
// the FCM message handler and the foreground service that runs the serving
// session. Logs carry priorities, timings and reason words; never the data.

// Who can sign for the owner while the vault is locked: the debug build's
// serving key store. The benchmark and release builds have none.
interface ServingKeyStore {
    fun signer(): MessageSigner?
    fun status(): String
    fun issue(): String
    fun clear(): String
}

class WakeReceiver : FirebaseMessagingService() {

    companion object {
        const val TAG = "PrivateVault"
        private val UUID = Regex("^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$")
        private val SID = Regex("^[0-9a-f]{32}$")
    }

    override fun onNewToken(token: String) {
        PvApp.of(this).devices.onNewToken(token)
    }

    override fun onMessageReceived(message: RemoteMessage) {
        val received = System.currentTimeMillis()
        val age = if (message.sentTime > 0) received - message.sentTime else -1
        val data = message.data
        val type = data["type"] ?: ""
        Log.i(TAG, "wake: priority ${message.priority} original ${message.originalPriority} age $age ms type ${type.take(16)}")
        if (type != "wake") return
        // FCM reserves the key "from": the caller is "viewer", the target "owner".
        val from = (data["viewer"] ?: "").lowercase()
        val to = (data["owner"] ?: "").lowercase()
        val sid = (data["sid"] ?: "").lowercase()
        if (!UUID.matches(from) || !UUID.matches(to) || !SID.matches(sid)) {
            Log.i(TAG, "wake: dropped (malformed)")
            return
        }
        val app = PvApp.of(this)
        val session = app.accounts.session
        if (session == null) {
            Log.i(TAG, "wake: dropped (signed out)")
            return
        }
        if (session.userId.lowercase() != to) {
            Log.i(TAG, "wake: dropped (other account)")
            return
        }
        if (from == to) {
            Log.i(TAG, "wake: dropped (self)")
            return
        }
        val info = WakeInfo(from, sid, received, message.priority, message.originalPriority, age)
        app.wakeHook?.invoke(this, info)
        ServeService.start(this, info)
    }
}

class ServeService : Service() {

    companion object {
        const val TAG = "PrivateVault"
        const val CHANNEL_ID = "connections"
        const val NOTIFICATION_ID = 5801
        const val WAKE_LOCK_MS = 90_000L
        const val INLINE_WAKE_LOCK_MS = 30_000L
        const val START_WAIT_MS = 3_000L
        private const val EXTRA_FROM = "from"
        private const val EXTRA_SID = "sid"
        private const val EXTRA_RECEIVED = "received"
        private const val EXTRA_PRIORITY = "priority"
        private const val EXTRA_ORIGINAL = "original"
        private const val EXTRA_AGE = "age"

        // The running session, for the lock listener.
        @Volatile private var current: ServeSession? = null
        // How the last start went: "started" or "refused"; the receiver waits for it.
        @Volatile private var startState: String? = null
        @Volatile private var startLatch = CountDownLatch(1)

        // Starts the foreground service for one wake. When the start is refused
        // (a downgraded message has no background start exemption) the session
        // runs inline on the caller's thread, within the window FCM gives it.
        fun start(context: Context, info: WakeInfo) {
            val app = PvApp.of(context)
            startLatch = CountDownLatch(1)
            startState = null
            val intent = Intent(context, ServeService::class.java)
                .putExtra(EXTRA_FROM, info.from).putExtra(EXTRA_SID, info.sid).putExtra(EXTRA_RECEIVED, info.receivedAtMs)
                .putExtra(EXTRA_PRIORITY, info.priority).putExtra(EXTRA_ORIGINAL, info.originalPriority).putExtra(EXTRA_AGE, info.ageMs)
            try {
                context.startForegroundService(intent)
            } catch (e: Exception) {
                Log.i(TAG, "serve: startForegroundService ${e.javaClass.simpleName}")
                startState = "refused"
            }
            if (startState == null) startLatch.await(START_WAIT_MS, TimeUnit.MILLISECONDS)
            if (startState != "refused") return
            Log.i(TAG, "serve: foreground refused, inline")
            info.fgs = "inline"
            info.fgsAfterMs = System.currentTimeMillis() - info.receivedAtMs
            val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
            val lock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "PrivateVault:serve")
            lock.acquire(INLINE_WAKE_LOCK_MS)
            try {
                runSession(app, info)
            } finally {
                if (lock.isHeld) lock.release()
            }
        }

        private fun runSession(app: PvApp, info: WakeInfo): String {
            val s = ServeSession(app, info, app.ownerSigner()) { Log.i(TAG, it) }
            current = s
            return try {
                s.run()
            } finally {
                current = null
            }
        }

        // The lock controller locked the vault: a session signed by the
        // identity key cannot go on.
        fun onVaultLocked() {
            val s = current ?: return
            if (s.signedByIdentity) s.cancel()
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
        if (intent == null || running) {
            if (intent != null) Log.i(TAG, "serve: busy, wake dropped")
            if (!running) stopSelf()
            return START_NOT_STICKY
        }
        val info = WakeInfo(
            intent.getStringExtra(EXTRA_FROM) ?: "", intent.getStringExtra(EXTRA_SID) ?: "", intent.getLongExtra(EXTRA_RECEIVED, System.currentTimeMillis()),
            intent.getIntExtra(EXTRA_PRIORITY, 0), intent.getIntExtra(EXTRA_ORIGINAL, 0), intent.getLongExtra(EXTRA_AGE, -1)
        )
        ensureChannel(this)
        val notification = Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("PrivateVault is connecting")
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
            Log.i(TAG, "serve: startForeground ${e.javaClass.simpleName}${if (refused) " (not allowed)" else ""}")
            startState = "refused"
            startLatch.countDown()
            stopSelf()
            return START_NOT_STICKY
        }
        info.fgs = "started"
        info.fgsAfterMs = System.currentTimeMillis() - info.receivedAtMs
        Log.i(TAG, "serve: foreground started after ${info.fgsAfterMs} ms")
        startState = "started"
        startLatch.countDown()
        running = true
        val app = PvApp.of(this)
        Thread({
            try {
                runSession(app, info)
            } catch (e: Exception) {
                Log.i(TAG, "serve: ${e.javaClass.simpleName}")
            } finally {
                running = false
                stopSelf()
            }
        }, "pv-serve").start()
        return START_NOT_STICKY
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        Log.i(TAG, "serve: foreground time limit, stopping")
        current?.cancel()
        stopSelf()
    }

    override fun onDestroy() {
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
        super.onDestroy()
    }
}

// Lines for the serve_status action: the serving key state and the record
// of past wakes.
object ServeStatus {
    fun lines(app: PvApp): List<String> {
        val out = ArrayList<String>()
        out.add("serving key: " + (app.servingKeys?.status() ?: "not available in this build"))
        val log = ServeLog.read(app)
        out.add("serve log: ${log.size} records")
        out.addAll(log)
        return out
    }
}
