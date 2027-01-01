package com.privatevault.app

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.util.concurrent.Executors

// The record of one share (docs/PHASE5C1_DESIGN.md Section 5.4): every
// request with its label and, for a view, its length. Revoke is here too.
class ShareDetailActivity : Activity(), LockController.Listener {

    companion object {
        const val EXTRA_SHARE = "share"

        // The text of one my_requests row.
        fun describe(r: RequestRow): String {
            val t = Iso.local(r.requestedAt)
            val label = r.label()
            val ms = r.lengthMs()
            val length = when {
                ms == null -> ""
                // The server wrote the end at the 5 minute limit (D-101).
                r.endByLimit() -> ", 5:00 at most, end not reported"
                else -> ", ${ms / 60_000}:${"%02d".format(ms / 1000 % 60)}"
            }
            val repeats = if (r.repeatCount > 0) ", asked again ${r.repeatCount} times within a minute" else ""
            val attempts = if (r.attempts > 1) ", ${r.attempts} attempts" else ""
            return "$t  @${r.requesterHandle}  $label$length$repeats$attempts"
        }
    }

    private val executor = Executors.newSingleThreadExecutor { r -> Thread(r, "pv-share-detail") }
    private val main = Handler(Looper.getMainLooper())
    private val app: PvApp by lazy { PvApp.of(this) }
    private val lock: LockController get() = app.lock
    private lateinit var list: LinearLayout
    private lateinit var status: TextView
    private lateinit var revokeButton: Button
    private var shareId = ""
    private var started = false

    private fun routeIfLocked(): Boolean {
        if (lock.state == LockState.UNLOCKED) return false
        startActivity(Intent(this, LockActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP))
        finish()
        return true
    }

    override fun onLockStateChanged(state: LockState) {
        if (started && state != LockState.UNLOCKED && !isFinishing) routeIfLocked()
    }

    override fun onUserInteraction() {
        super.onUserInteraction()
        lock.touch()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.setFlags(WindowManager.LayoutParams.FLAG_SECURE, WindowManager.LayoutParams.FLAG_SECURE)
        if (routeIfLocked()) return
        shareId = intent?.getStringExtra(EXTRA_SHARE) ?: ""
        if (shareId.isEmpty()) {
            finish()
            return
        }
        lock.addListener(this)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24, 24, 24, 24)
        }
        root.addView(TextView(this).apply { textSize = 18f; text = "Share ${shareId.take(8)}" })
        list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(ScrollView(this).apply {
            addView(list)
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
        })
        status = TextView(this)
        root.addView(status)
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        revokeButton = Button(this).apply { text = "Revoke share"; isEnabled = false; setOnClickListener { revoke() } }
        row.addView(revokeButton)
        row.addView(Button(this).apply { text = "Back"; setOnClickListener { finish() } })
        root.addView(row)
        setContentView(root)
    }

    override fun onStart() {
        super.onStart()
        started = true
        if (routeIfLocked()) return
        refresh()
    }

    override fun onStop() {
        started = false
        super.onStop()
    }

    override fun onDestroy() {
        if (this::list.isInitialized) lock.removeListener(this)
        executor.shutdown()
        super.onDestroy()
    }

    private fun setStatus(text: String) {
        main.post { if (!isFinishing) status.text = text }
    }

    private fun refresh() {
        setStatus("loading")
        executor.execute {
            val share = try {
                app.accounts.withSession { app.accountService.myShares(it) }.firstOrNull { it.shareId == shareId }
            } catch (e: Exception) {
                null
            }
            val rows = try {
                app.accounts.withSession { app.accountService.myRequests(it, shareId) }
            } catch (e: AccountException) {
                setStatus(if (e.raisedWord != null) "Refused (${e.raisedWord})" else "Could not load (${e.kind.name.lowercase()})")
                return@execute
            } catch (e: Exception) {
                setStatus("Could not load (${e.javaClass.simpleName})")
                return@execute
            }
            main.post {
                if (isFinishing) return@post
                list.removeAllViews()
                if (share != null) {
                    list.addView(TextView(this).apply {
                        text = "To @${share.recipientHandle}, made ${Iso.local(share.createdAt)}" +
                            (share.revokedAt?.let { ", revoked ${Iso.local(it)}" } ?: "")
                    })
                }
                if (rows.isEmpty()) list.addView(TextView(this).apply { text = "No requests yet" })
                for (r in rows) list.addView(TextView(this).apply { text = describe(r) })
                revokeButton.isEnabled = share != null && share.revokedAt == null
                status.text = "${rows.size} requests"
            }
        }
    }

    private fun revoke() {
        revokeButton.isEnabled = false
        setStatus("revoking")
        executor.execute {
            val ok = app.shares.revoke(shareId)
            setStatus(if (ok) "Revoked" else "Revoked on this phone; the server will be told later")
            refresh()
        }
    }
}
