package com.privatevault.app

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue

// Hands the verified copy and the stop signal from the request session to
// the viewer, and the outcome to a waiting script. One view at a time.
// Hands the copy and the session it belongs to from the waiting screen to
// the viewer, so the viewer reports opened and closed to that session and
// to no other (a close from an earlier viewer must not end a later request).
object ViewBridge {
    class Handoff(val copy: ByteArray, val session: RequestSession)

    @Volatile private var handoff: Handoff? = null
    @Volatile var holdMs = 0L
    val results = LinkedBlockingQueue<String>()

    fun put(bytes: ByteArray, session: RequestSession) { handoff = Handoff(bytes, session) }
    fun take(): Handoff? { val h = handoff; handoff = null; return h }
}

// "Waiting for approval" (docs/PHASE5C1_DESIGN.md Section 10): the request
// for one share, then the viewer. Leaving the screen cancels the request.
class RequestActivity : Activity(), LockController.Listener, RequestSession.Listener {

    companion object {
        const val EXTRA_SHARE = "share"
        const val EXTRA_BADSIG = "badsig"
        const val EXTRA_HOLD_MS = "hold_ms"
        const val EXTRA_SCRIPTED = "scripted"
        private const val TAG = "PrivateVault"
    }

    private val executor = Executors.newSingleThreadExecutor { r -> Thread(r, "pv-request-screen") }
    private val main = Handler(Looper.getMainLooper())
    private val app: PvApp by lazy { PvApp.of(this) }
    private val lock: LockController get() = app.lock
    private lateinit var status: TextView
    private lateinit var keyChanged: LinearLayout
    private lateinit var notice: LinearLayout
    private lateinit var cancelButton: Button
    private var shareId = ""
    private var share: SharedWithMe? = null
    private var session: RequestSession? = null
    private var viewerStarted = false
    private var over = false
    private var started = false
    private var scripted = false

    private fun routeIfLocked(): Boolean {
        if (lock.state == LockState.UNLOCKED) return false
        startActivity(Intent(this, LockActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP))
        finish()
        return true
    }

    override fun onLockStateChanged(state: LockState) {
        if (state != LockState.UNLOCKED && !isFinishing) {
            session?.cancel()
            if (started) routeIfLocked() else finish()
        }
    }

    override fun onUserInteraction() {
        super.onUserInteraction()
        lock.touch()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.setFlags(WindowManager.LayoutParams.FLAG_SECURE, WindowManager.LayoutParams.FLAG_SECURE)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (routeIfLocked()) return
        shareId = intent?.getStringExtra(EXTRA_SHARE) ?: ""
        if (shareId.isEmpty()) {
            finish()
            return
        }
        scripted = intent?.getBooleanExtra(EXTRA_SCRIPTED, false) == true
        ViewBridge.holdMs = intent?.getLongExtra(EXTRA_HOLD_MS, 0L) ?: 0L
        lock.addListener(this)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24, 24, 24, 24)
        }
        root.addView(TextView(this).apply { textSize = 18f; text = "Waiting for approval" })
        status = TextView(this).apply { text = "loading" }
        root.addView(status)
        notice = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            addView(TextView(this@RequestActivity).apply { text = "The owner sees every request and viewing, with its date and time." })
            addView(Button(this@RequestActivity).apply {
                text = "Continue"
                setOnClickListener {
                    notice.visibility = View.GONE
                    app.shareRecord.setNoticeShown()
                    begin()
                }
            })
        }
        root.addView(notice)
        keyChanged = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            val t = TextView(this@RequestActivity)
            addView(t)
            val row = LinearLayout(this@RequestActivity).apply { orientation = LinearLayout.HORIZONTAL }
            row.addView(Button(this@RequestActivity).apply {
                text = "Continue"
                setOnClickListener {
                    keyChanged.visibility = View.GONE
                    val s = share
                    if (s?.ownerKey != null) app.shareRecord.putContact(s.ownerId, s.ownerHandle, s.ownerKey)
                    begin()
                }
            })
            row.addView(Button(this@RequestActivity).apply { text = "Cancel"; setOnClickListener { finish() } })
            addView(row)
            tag = t
        }
        root.addView(keyChanged)
        cancelButton = Button(this).apply { text = "Cancel"; setOnClickListener { leave("cancelled by user") } }
        root.addView(cancelButton)
        setContentView(root)
        executor.execute { load() }
    }

    // The share row with the owner's key, then the key comparison of 8.7 and
    // the notice of 4.2 step 1.
    private fun load() {
        val s = try {
            app.accounts.withSession { app.accountService.sharedWithMe(it) }.firstOrNull { it.shareId == shareId }
        } catch (e: Exception) {
            fail("load", "Could not load (${(e as? AccountException)?.kind?.name?.lowercase() ?: e.javaClass.simpleName})")
            return
        }
        if (s == null) {
            fail("gone", "Not available")
            return
        }
        share = s
        val key = s.ownerKey
        if (key == null) {
            fail("no_key", "Not available")
            return
        }
        val known = app.shareRecord.contact(s.ownerId)
        main.post {
            if (isFinishing) return@post
            if (known != null && !known.key.contentEquals(key)) {
                (keyChanged.tag as TextView).text = "The key of @${s.ownerHandle} has changed. Continue only if you know why (new phone or reinstall)"
                keyChanged.visibility = View.VISIBLE
                status.text = ""
                return@post
            }
            if (known == null) app.shareRecord.putContact(s.ownerId, s.ownerHandle, key)
            if (!app.shareRecord.noticeShown() && !scripted) {
                notice.visibility = View.VISIBLE
                status.text = ""
                return@post
            }
            if (scripted) app.shareRecord.setNoticeShown()
            begin()
        }
    }

    private fun begin() {
        val s = share ?: return
        status.text = "Asking @${s.ownerHandle}"
        val bad = intent?.getBooleanExtra(EXTRA_BADSIG, false) == true
        session = RequestSession(app, s, this, bad).also { it.start() }
    }

    override fun onStart() {
        super.onStart()
        started = true
        lock.holdIdle("waiting")
        if (routeIfLocked()) return
        if (viewerStarted) finishWith(session?.lastOutcome?.takeIf { it.isNotEmpty() } ?: "closed")
    }

    override fun onStop() {
        started = false
        lock.releaseIdle("waiting")
        // Home or another app while waiting: the request is cancelled (P5C-3).
        if (!isFinishing && !viewerStarted && !over && session != null) leave("left")
        super.onStop()
    }

    override fun onDestroy() {
        if (this::status.isInitialized) lock.removeListener(this)
        executor.shutdown()
        super.onDestroy()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        leave("back")
    }

    private fun leave(reason: String) {
        if (!over) {
            over = true
            session?.cancel()
            Log.i(TAG, "request: screen left ($reason)")
        }
        finishWith("cancelled")
    }

    private fun finishWith(outcome: String) {
        if (scripted) ViewBridge.results.offer(outcome)
        if (!isFinishing) finish()
    }

    private fun fail(word: String, message: String) {
        onRequestFailed(word, message)
    }

    override fun onRequestState(text: String) {
        main.post { if (!isFinishing) status.text = text }
    }

    override fun onCopy(copy: ByteArray) {
        val s = session ?: return
        ViewBridge.put(copy, s)
        main.post {
            if (isFinishing || over) {
                ViewBridge.take()?.copy?.fill(0)
                s.closed()
                return@post
            }
            viewerStarted = true
            status.text = "Opening"
            startActivity(Intent(this, RecipientViewerActivity::class.java))
        }
    }

    override fun onRequestFailed(word: String, message: String) {
        over = true
        Log.i(TAG, "request: failed $word")
        main.post {
            if (isFinishing) return@post
            status.text = message
            cancelButton.text = "Close"
            if (scripted) finishWith(word)
        }
    }

    override fun onViewStopped(reason: String) {
        session?.viewerStop?.invoke(reason)
    }
}
