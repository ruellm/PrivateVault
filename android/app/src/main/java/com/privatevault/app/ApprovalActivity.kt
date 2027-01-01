package com.privatevault.app

import android.app.Activity
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

// A request to view one shared photo (docs/PHASE5C1_DESIGN.md Section 8.2).
// The screen needs the vault open: it decodes the photo, verifies the
// request signature under the key the record holds for the requester, and
// prepares the copy and the session key while it waits. Allow hands the
// prepared session to ServeService; Deny, a cancel, a missed request, or a
// lock before Allow wipe what was prepared.
class ApprovalActivity : Activity(), LockController.Listener, ViewSession.Listener, RequestInbox.Listener {

    companion object {
        const val EXTRA_REQUEST = "request"
        const val EXTRA_AUTO = "auto"
        private const val TAG = "PrivateVault"
        private const val TIMER_MS = 1000L
    }

    private val executor = Executors.newSingleThreadExecutor { r -> Thread(r, "pv-approval") }
    private val main = Handler(Looper.getMainLooper())
    private val app: PvApp by lazy { PvApp.of(this) }
    private val lock: LockController get() = app.lock
    private lateinit var photo: PhotoView
    private lateinit var headline: TextView
    private lateinit var detail: TextView
    private lateinit var status: TextView
    private lateinit var allowButton: Button
    private lateinit var denyButton: Button
    private lateinit var stopButton: Button
    private lateinit var revokeButton: Button
    private lateinit var closeButton: Button
    private var bitmap: Bitmap? = null
    private var requestId = ""
    private var shareId = ""
    private var session: ViewSession? = null
    private var allowed = false
    private var finished = false
    private var started = false
    private var viewStartMs = 0L
    private val poll = object : Runnable {
        override fun run() {
            if (isFinishing || finished || allowed) return
            executor.execute { pollState() }
            main.postDelayed(this, Sessions.POLL_MS)
        }
    }
    private val timer = object : Runnable {
        override fun run() {
            if (isFinishing) return
            val s = session
            if (s != null && s.viewing && viewStartMs > 0) {
                val left = (Sessions.VIEW_LIMIT_MS - (System.currentTimeMillis() - viewStartMs)) / 1000
                status.text = "Viewing now, ${maxOf(0, left / 60)}:${"%02d".format(maxOf(0, left % 60))} left"
            }
            main.postDelayed(this, TIMER_MS)
        }
    }

    private fun routeIfLocked(): Boolean {
        if (lock.state == LockState.UNLOCKED) return false
        startActivity(Intent(this, LockActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP))
        finish()
        return true
    }

    override fun onLockStateChanged(state: LockState) {
        if (state != LockState.UNLOCKED && !isFinishing) {
            // Before Allow the session wipes itself through ViewSessions.onVaultLocked.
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
        if (routeIfLocked()) return
        requestId = intent?.getStringExtra(EXTRA_REQUEST) ?: ""
        if (requestId.isEmpty()) {
            finish()
            return
        }
        lock.addListener(this)
        app.inbox.addListener(this)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24, 24, 24, 24)
        }
        headline = TextView(this).apply { textSize = 18f; text = "Request to view" }
        detail = TextView(this)
        status = TextView(this).apply { setTextColor(Color.DKGRAY) }
        root.addView(headline)
        root.addView(detail)
        val frame = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        photo = PhotoView(this)
        frame.addView(photo, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        root.addView(frame, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        root.addView(status)
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER }
        allowButton = Button(this).apply { text = "Allow"; isEnabled = false; setOnClickListener { allow() } }
        denyButton = Button(this).apply { text = "Deny"; isEnabled = false; setOnClickListener { deny() } }
        stopButton = Button(this).apply { text = "Stop"; visibility = View.GONE; setOnClickListener { stopView() } }
        revokeButton = Button(this).apply { text = "Revoke share"; isEnabled = false; setOnClickListener { revoke() } }
        closeButton = Button(this).apply { text = "Close"; visibility = View.GONE; setOnClickListener { finish() } }
        row.addView(allowButton)
        row.addView(denyButton)
        row.addView(stopButton)
        row.addView(revokeButton)
        row.addView(closeButton)
        root.addView(ScrollView(this).apply { addView(row) })
        setContentView(root)
        status.text = "loading"
        executor.execute { open() }
        if (intent?.getStringExtra(EXTRA_AUTO) == null) {
            // Debug scripts set the answer before the screen opens.
            ApprovalScript.pending?.let { intent?.putExtra(EXTRA_AUTO, it) }
        }
    }

    override fun onStart() {
        super.onStart()
        started = true
        routeIfLocked()
    }

    override fun onStop() {
        started = false
        super.onStop()
    }

    override fun onDestroy() {
        main.removeCallbacks(poll)
        main.removeCallbacks(timer)
        if (this::photo.isInitialized) {
            lock.removeListener(this)
            app.inbox.removeListener(this)
        }
        session?.listener = null
        if (!allowed) session?.wipeBeforeAllow("screen closed")
        dropPhoto()
        executor.shutdown()
        super.onDestroy()
    }

    private fun dropPhoto() {
        if (this::photo.isInitialized) photo.setPhoto(null, 0)
        PhotoLoader.dispose(bitmap)
        bitmap = null
    }

    // Worker: the row, the share in the record, the signature, the photo,
    // the count, then the prepared session.
    private fun open() {
        val vault = app.vaultSession.vault ?: return end("vault not open")
        val row = app.inbox.row(requestId) ?: return end("The request is no longer available")
        shareId = row.shareId
        if (row.outcome != "pending") {
            app.inbox.remove(requestId, row.outcome)
            return end("The request is ${row.outcome}")
        }
        val share = app.shareRecord.share(row.shareId)
        val contact = app.shareRecord.contact(row.requesterId)
        if (share == null || contact == null || share.revoked) {
            main.post {
                headline.text = "This share is not on this phone"
                detail.text = "Request from @${row.requesterHandle}"
                revokeButton.isEnabled = share != null && !share.revoked
                closeButton.visibility = View.VISIBLE
                status.text = if (share?.revoked == true) "The share is revoked" else "Nothing is prepared for it"
            }
            return
        }
        val sid = row.sid ?: ""
        val ts = row.requestTs
        val sig = row.requestSig ?: ""
        val requestedAt = Iso.ms(row.requestedAt)
        val ok = ts != null && sig.isNotEmpty() && sid.isNotEmpty() &&
            Math.abs(ts - requestedAt) < 5L * 60L * 1000L &&
            SignedMessages.verifyRequest(contact.key, row.shareId, row.requesterId, sid, ts, sig)
        val seen = ok && app.inbox.signatureSeen(requestId, sig)
        if (!ok || seen) {
            Log.i(TAG, "approval: ${requestId.take(8)} signature ${if (!ok) "failed" else "repeated"}, not shown")
            main.post {
                headline.text = "A request for this photo could not be verified and was not shown"
                detail.text = ""
                revokeButton.isEnabled = true
                closeButton.visibility = View.VISIBLE
                status.text = ""
            }
            return
        }
        val asked = try {
            app.accounts.withSession { app.accountService.myRequests(it, row.shareId) }
                .count { it.requesterId == row.requesterId && it.id != requestId }
        } catch (e: Exception) {
            -1
        }
        val loaded = PhotoLoader.load(vault, NativeBridge.fromHex(share.objectHex), resources.displayMetrics.widthPixels, resources.displayMetrics.heightPixels)
        val askedAt = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(Date(requestedAt))
        main.post {
            if (isFinishing) {
                if (loaded is PhotoLoader.Loaded.Photo) PhotoLoader.dispose(loaded.bitmap)
                return@post
            }
            headline.text = "@${contact.handle} asks to view this photo"
            detail.text = "Asked at $askedAt" + (if (asked >= 0) ", asked $asked times before for this photo" else "")
            if (loaded is PhotoLoader.Loaded.Photo) {
                bitmap = loaded.bitmap
                photo.setPhoto(loaded.bitmap, loaded.turnDegrees)
            } else {
                status.text = "photo: ${loaded.label()}"
            }
        }
        val times = app.inbox.timesOf(requestId)
        val s = ViewSession(app, requestId, row.shareId, row.requesterId, contact.key, contact.handle, sid, share.objectHex, requestedAt,
            if (times != null && times.first >= 0) times.first else System.currentTimeMillis())
        if (times != null) s.noteReceiptAt(times.second)
        s.listener = this
        ViewSessions.put(s)
        session = s
        val reason = s.prepare(vault)
        if (reason != null) {
            ViewSessions.remove(requestId)
            return end("Could not prepare the copy: $reason")
        }
        if (app.inbox.wasCancelled(requestId)) {
            s.wipeBeforeAllow("cancelled")
            return end("The request was cancelled")
        }
        main.post {
            if (isFinishing) return@post
            status.text = "Waiting for your answer"
            allowButton.isEnabled = true
            denyButton.isEnabled = true
            revokeButton.isEnabled = true
            main.postDelayed(poll, Sessions.POLL_MS)
            val auto = intent?.getStringExtra(EXTRA_AUTO)
            if (auto == "allow") allow() else if (auto == "deny") deny()
        }
    }

    private fun pollState() {
        val row = try {
            app.accounts.withSession { app.accountService.requestState(it, requestId) }
        } catch (e: Exception) {
            null
        } ?: return
        if (row.outcome != "pending" && !allowed) {
            session?.wipeBeforeAllow(row.outcome)
            app.inbox.remove(requestId, row.outcome)
            end(if (row.outcome == "cancelled") "The request was cancelled" else "The request is ${row.outcome}")
        }
    }

    // Closes the screen with a line; the inbox entry is gone already.
    private fun end(text: String) {
        if (finished) return
        finished = true
        Log.i(TAG, "approval: ${requestId.take(8)} $text")
        main.post {
            status.text = text
            allowButton.isEnabled = false
            denyButton.isEnabled = false
            stopButton.visibility = View.GONE
            closeButton.visibility = View.VISIBLE
            dropPhoto()
            main.postDelayed({ if (!isFinishing) finish() }, 1500)
        }
    }

    private fun allow() {
        val s = session ?: return
        allowButton.isEnabled = false
        denyButton.isEnabled = false
        status.text = "Allowing"
        executor.execute {
            val r = try {
                app.accounts.withSession { app.accountService.answerRequest(it, requestId, "allowed") }
            } catch (e: AccountException) {
                return@execute end("Could not answer: ${e.raisedWord ?: e.kind.name.lowercase()}")
            } catch (e: Exception) {
                return@execute end("Could not answer: ${e.javaClass.simpleName}")
            }
            if (r.status != "allowed" || r.viewCode == null) {
                s.wipeBeforeAllow(r.status)
                app.inbox.remove(requestId, r.status)
                return@execute end("The request is ${r.status}")
            }
            if (r.sid != null && r.sid.isNotEmpty()) s.sid = r.sid
            allowed = true
            app.inbox.remove(requestId, "allowed")
            if (!s.allow(r.viewCode)) return@execute end("The copy is gone")
            ServeService.start(this, requestId)
            main.post {
                if (isFinishing) return@post
                main.removeCallbacks(poll)
                status.text = "Allowed, waiting for the other phone"
                stopButton.visibility = View.VISIBLE
                dropPhoto()
                main.postDelayed(timer, TIMER_MS)
            }
        }
    }

    private fun deny() {
        val s = session
        allowButton.isEnabled = false
        denyButton.isEnabled = false
        status.text = "Denying"
        executor.execute {
            s?.wipeBeforeAllow("denied")
            val word = try {
                app.accounts.withSession { app.accountService.answerRequest(it, requestId, "denied") }.status
            } catch (e: AccountException) {
                e.raisedWord ?: e.kind.name.lowercase()
            } catch (e: Exception) {
                e.javaClass.simpleName
            }
            app.inbox.remove(requestId, "denied")
            end("Denied ($word)")
        }
    }

    private fun stopView() {
        stopButton.isEnabled = false
        session?.cancel("stopped")
    }

    private fun revoke() {
        revokeButton.isEnabled = false
        allowButton.isEnabled = false
        denyButton.isEnabled = false
        executor.execute {
            val id = shareId
            if (id.isEmpty()) return@execute end("No share")
            session?.wipeBeforeAllow("revoked")
            val ok = app.shares.revoke(id)
            end(if (ok) "Share revoked" else "Share revoked on this phone; the server will be told later")
        }
    }

    override fun onViewState(text: String) {
        main.post {
            if (isFinishing) return@post
            if (text.startsWith("viewing") && viewStartMs == 0L) viewStartMs = System.currentTimeMillis()
            status.text = text
        }
    }

    override fun onViewEnded(outcome: String) {
        main.post {
            if (isFinishing) return@post
            main.removeCallbacks(timer)
            stopButton.visibility = View.GONE
            closeButton.visibility = View.VISIBLE
            status.text = "Over: $outcome"
        }
    }

    override fun onInboxChanged() {
        if (allowed || finished || !this::status.isInitialized) return
        if (app.inbox.wasCancelled(requestId)) {
            executor.execute {
                session?.wipeBeforeAllow("cancelled")
                end("The request was cancelled")
            }
        }
    }
}

// The scripted answer for the next approval screen (design Section 12,
// approve=allow|deny). Debug scripts set it; the screen consumes it.
object ApprovalScript {
    @Volatile var pending: String? = null
        get() { val v = field; field = null; return v }
}
