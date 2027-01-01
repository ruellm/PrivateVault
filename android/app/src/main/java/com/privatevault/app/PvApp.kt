package com.privatevault.app

import android.app.Activity
import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.google.firebase.FirebaseApp
import com.google.firebase.FirebaseOptions
import java.io.File
import java.util.concurrent.Executors

// Process-scoped owners. The open vault and the capture pipeline live here so
// an activity recreation (rotation, backgrounding) does not close the vault or
// cancel an encrypt in progress.
class PvApp : Application(), RequestInbox.Listener {
    lateinit var vaultSession: VaultSession
        private set
    lateinit var captureSession: CaptureSession
        private set
    lateinit var videoRecorder: VideoRecorder
        private set
    lateinit var lock: LockController
        private set
    // Phase 5A (docs/PHASE5A_DESIGN.md Section 4): the account session, the
    // identity key of this installation, and the profile.
    lateinit var identityKeys: IdentityKeys
        private set
    lateinit var accounts: AccountManager
        private set
    lateinit var profiles: ProfileRepository
        private set
    // Phase 5B (docs/PHASE5B_DESIGN.md Sections 5, 8, 10): the HTTP service
    // itself, the signaling client, the device registry.
    lateinit var accountService: AccountService
        private set
    lateinit var signaling: SignalingService
        private set
    lateinit var devices: DeviceRegistry
        private set
    // Stage 5C1 (docs/PHASE5C1_DESIGN.md Sections 8 and 9): the share record,
    // the sharing actions, the inbox of pending requests.
    lateinit var shareRecord: ShareRecord
        private set
    lateinit var shares: Shares
        private set
    lateinit var inbox: RequestInbox
        private set

    private val main = Handler(Looper.getMainLooper())
    private val unlockWorker = Executors.newSingleThreadExecutor { r -> Thread(r, "pv-unlock-tasks") }
    // The activity in front, for the approval route of Section 8.1.
    @Volatile private var resumed: Activity? = null

    override fun onCreate() {
        super.onCreate()
        NativeBridge.nativeInit()
        vaultSession = VaultSession(this)
        captureSession = CaptureSession(this, vaultSession)
        videoRecorder = VideoRecorder(this, vaultSession, captureSession)
        identityKeys = IdentityKeys(vaultSession)
        val service = SupabaseHttpAccountService(BuildConfig.SUPABASE_URL, BuildConfig.SUPABASE_ANON_KEY)
        accountService = service
        accounts = AccountManager(service, SessionStore(this))
        profiles = ProfileRepository(service, accounts)
        signaling = RealtimeSignalingService(BuildConfig.SUPABASE_URL, BuildConfig.SUPABASE_ANON_KEY)
        initFirebase()
        devices = DeviceRegistry(this, service, accounts)
        shareRecord = ShareRecord(vaultSession)
        shares = Shares(this)
        inbox = RequestInbox(this)
        inbox.addListener(this)
        lock = LockController(this, vaultSession, captureSession, videoRecorder, identityKeys)
        // Erase (D-093): every share is revoked on the server before the
        // files go, from the vault screen and from the lock screen alike.
        lock.preEraseHook = { shares.revokeAllBestEffort("erase") }
        lock.eraseHook = {
            devices.remove()
            accounts.destroy()
            profiles.clearCache()
            shareRecord.drop()
        }
        lock.start()
        lock.addListener(object : LockController.Listener {
            override fun onLockStateChanged(state: LockState) {
                if (state == LockState.UNLOCKED) unlockWorker.execute { onUnlocked() }
                if (state != LockState.UNLOCKED) {
                    shareRecord.drop()
                    ViewSessions.onVaultLocked()
                }
            }
        })
        // Lock triggers (docs/PHASE3A_DESIGN.md Section 5): the whole app
        // going to the background, and the screen turning off. Background
        // means no activity has been started for 700 ms after the last one
        // stopped; the delay lets a rotation or a permission dialog pass.
        // Counted here rather than through ProcessLifecycleOwner, whose
        // androidx.startup initializer the manifest removes (D-013, D-020).
        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            private var started = 0
            private val handler = Handler(Looper.getMainLooper())
            private val check = Runnable { if (started == 0) lock.requestLock("background") }
            override fun onActivityStarted(activity: Activity) {
                started++
                handler.removeCallbacks(check)
            }
            override fun onActivityStopped(activity: Activity) {
                started--
                if (started == 0) handler.postDelayed(check, BACKGROUND_DELAY_MS)
            }
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {}
            override fun onActivityResumed(activity: Activity) {
                resumed = activity
                main.post { showApprovalIfPossible() }
            }
            override fun onActivityPaused(activity: Activity) {
                if (resumed === activity) resumed = null
            }
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
            override fun onActivityDestroyed(activity: Activity) {}
        })
        val screenOff = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (intent?.action == Intent.ACTION_SCREEN_OFF) lock.requestLock("screen off")
            }
        }
        val filter = IntentFilter(Intent.ACTION_SCREEN_OFF)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(screenOff, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(screenOff, filter)
        }
        if (BuildConfig.DEBUG) {
            // The video prototype lives in the debug source set only.
            try {
                Class.forName("com.privatevault.app.DebugVideoProbes").getDeclaredConstructor().newInstance()
            } catch (e: ClassNotFoundException) {
            }
        }
        Upgrades.cleanServingKey(this)
        // A signed-in install registers its push token once per token.
        devices.register()
    }

    // After every unlock (8.1, 8.6, 9): the record, the pending revokes, the
    // pending requests. A vault without a record revokes everything on the
    // server once and then gets an empty record (D-093).
    private fun onUnlocked() {
        try {
            val had = shareRecord.load()
            if (!had && accounts.signedIn) {
                shares.revokeAllBestEffort("no record")
                shareRecord.storeEmpty()
            } else if (!had) {
                shareRecord.storeEmpty()
            }
        } catch (e: Exception) {
            Log.i("PrivateVault", "share record: ${e.javaClass.simpleName} at unlock")
        }
        if (accounts.signedIn) {
            shares.flush()
            inbox.fetch()
        }
        // A request that arrived while locked waits for the record.
        main.post { showApprovalIfPossible() }
    }

    // Section 8.1: a request can be put on the screen when the vault is open,
    // the share record is loaded and one of our screens is in front.
    fun canShowApproval(): Boolean =
        lock.state == LockState.UNLOCKED && shareRecord.isLoaded && resumed != null && resumed !is LockActivity

    // Opens the approval screen for the oldest request not yet shown.
    fun showApprovalIfPossible() {
        val front = resumed ?: return
        if (!canShowApproval()) return
        if (front is ApprovalActivity || front is RequestActivity || front is RecipientViewerActivity) return
        val next = inbox.nextToShow() ?: return
        inbox.markShown(next.id)
        front.startActivity(Intent(front, ApprovalActivity::class.java).putExtra(ApprovalActivity.EXTRA_REQUEST, next.id))
    }

    override fun onInboxChanged() {
        showApprovalIfPossible()
    }

    // A new_share push on the recipient's phone: the inbox screen refreshes
    // when open; otherwise the neutral notice.
    @Volatile var newShareListener: (() -> Unit)? = null

    fun onNewShare(context: Context) {
        val l = newShareListener
        if (l != null && lock.state == LockState.UNLOCKED) {
            main.post { l() }
            return
        }
        inbox.ensureChannel(context)
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val open = PendingIntent.getActivity(
            context, 1, Intent(context, LockActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        nm.notify(NEW_SHARE_NOTIFICATION_ID, Notification.Builder(context, RequestInbox.CHANNEL_ID)
            .setContentTitle("PrivateVault")
            .setContentText("You have something new")
            .setSmallIcon(android.R.drawable.stat_notify_more)
            .setContentIntent(open)
            .setAutoCancel(true)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .build())
        Log.i("PrivateVault", "push: new share notice posted")
    }

    // Firebase from BuildConfig, without the Google services plugin (D-066).
    // With any value missing nothing initializes and push reports not configured.
    private fun initFirebase() {
        val values = listOf(BuildConfig.FIREBASE_PROJECT_ID, BuildConfig.FIREBASE_APP_ID, BuildConfig.FIREBASE_API_KEY, BuildConfig.FIREBASE_SENDER_ID)
        if (values.any { it.isEmpty() }) {
            Log.i("PrivateVault", "push: not configured")
            return
        }
        if (FirebaseApp.getApps(this).isNotEmpty()) return
        val options = FirebaseOptions.Builder()
            .setProjectId(BuildConfig.FIREBASE_PROJECT_ID)
            .setApplicationId(BuildConfig.FIREBASE_APP_ID)
            .setApiKey(BuildConfig.FIREBASE_API_KEY)
            .setGcmSenderId(BuildConfig.FIREBASE_SENDER_ID)
            .build()
        try {
            FirebaseApp.initializeApp(this, options)
        } catch (e: IllegalStateException) {
            Log.i("PrivateVault", "push: init ${e.javaClass.simpleName}")
        }
    }

    companion object {
        const val BACKGROUND_DELAY_MS = 700L
        const val NEW_SHARE_NOTIFICATION_ID = 5803
        fun of(context: Context): PvApp = context.applicationContext as PvApp
    }
}

// The one open vault of the process.
class VaultSession(private val context: Context) {
    val provider: KeystoreKeyProvider by lazy { KeystoreKeyProvider(context) }
    private var current: Vault? = null

    val vault: Vault?
        @Synchronized get() = current

    val filesDir: File get() = context.filesDir

    // Replaces the open vault with one opened by the caller: the lock
    // controller after an unlock, or a test.
    @Synchronized
    fun adopt(v: Vault) {
        current?.close()
        current = v
    }

    @Synchronized
    fun close() {
        current?.close()
        current = null
    }
}
