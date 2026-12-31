package com.privatevault.app

import android.app.Activity
import android.app.Application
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

// Process-scoped owners. The open vault and the capture pipeline live here so
// an activity recreation (rotation, backgrounding) does not close the vault or
// cancel an encrypt in progress.
class PvApp : Application() {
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
    // Phase 5B (docs/PHASE5B_DESIGN.md Sections 5, 8, 10, 11): the HTTP
    // service itself, the signaling client, the device registry, and the
    // serving key store of the debug build.
    lateinit var accountService: AccountService
        private set
    lateinit var signaling: SignalingService
        private set
    lateinit var devices: DeviceRegistry
        private set
    @Volatile var servingKeys: ServingKeyStore? = null
    // Stage 5C1 Milestone A trial hooks (debug build): a wake that arrives,
    // and the intent the lock screen opens after a PIN.
    @Volatile var wakeHook: ((Context, WakeInfo) -> Unit)? = null
    @Volatile var afterUnlockHook: ((Context, Intent) -> Unit)? = null

    // Who signs for the owner now: the identity key while the vault is open,
    // else a certified serving key, else nobody.
    fun ownerSigner(): MessageSigner? =
        if (vaultSession.vault != null) IdentitySigner(identityKeys) else servingKeys?.signer()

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
        lock = LockController(this, vaultSession, captureSession, videoRecorder, identityKeys)
        lock.eraseHook = {
            devices.remove()
            accounts.destroy()
            profiles.clearCache()
            servingKeys?.clear()
        }
        lock.start()
        lock.addListener(object : LockController.Listener {
            override fun onLockStateChanged(state: LockState) {
                if (state == LockState.LOCKED) ServeService.onVaultLocked()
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
            override fun onActivityResumed(activity: Activity) {}
            override fun onActivityPaused(activity: Activity) {}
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
            // The video prototype and the serving key store live in the debug
            // source set only.
            try {
                Class.forName("com.privatevault.app.DebugVideoProbes").getDeclaredConstructor().newInstance()
                Class.forName("com.privatevault.app.DebugHooks").getDeclaredConstructor(PvApp::class.java).newInstance(this)
            } catch (e: ClassNotFoundException) {
            }
        }
        // A signed-in install registers its push token once per token.
        devices.register()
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
