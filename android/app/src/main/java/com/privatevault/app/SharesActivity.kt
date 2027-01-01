package com.privatevault.app

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputFilter
import android.text.InputType
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.util.concurrent.Executors

// "Shared by me" (docs/PHASE5C1_DESIGN.md Section 5.4): one row per share
// from my_shares, revoked ones greyed, each opening its record. The view
// code lookup of P5C-19 is at the bottom.
class SharesActivity : Activity(), LockController.Listener {

    private val executor = Executors.newSingleThreadExecutor { r -> Thread(r, "pv-shares") }
    private val main = Handler(Looper.getMainLooper())
    private val app: PvApp by lazy { PvApp.of(this) }
    private val lock: LockController get() = app.lock
    private lateinit var list: LinearLayout
    private lateinit var status: TextView
    private lateinit var codeField: EditText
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
        lock.addListener(this)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24, 24, 24, 24)
        }
        root.addView(TextView(this).apply { textSize = 18f; text = "Shared by me" })
        list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(ScrollView(this).apply {
            addView(list)
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
        })
        status = TextView(this)
        root.addView(status)
        root.addView(TextView(this).apply { text = "Find a view code seen on a copy" })
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        codeField = EditText(this).apply {
            hint = "code"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
            filters = arrayOf(InputFilter.LengthFilter(12))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        row.addView(codeField)
        row.addView(Button(this).apply { text = "Find"; setOnClickListener { findCode() } })
        root.addView(row)
        root.addView(Button(this).apply { text = "Back"; setOnClickListener { finish() } })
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
        if (!app.accounts.signedIn) {
            setStatus("Sign in first")
            return
        }
        setStatus("loading")
        executor.execute {
            val rows = try {
                app.accounts.withSession { app.accountService.myShares(it) }
            } catch (e: Exception) {
                setStatus("Could not load (${(e as? AccountException)?.kind?.name?.lowercase() ?: e.javaClass.simpleName})")
                return@execute
            }
            main.post {
                if (isFinishing) return@post
                list.removeAllViews()
                for (r in rows) {
                    val onPhone = app.shareRecord.share(r.shareId)
                    val where = if (onPhone == null) " (not on this phone)" else ""
                    val line = "@${r.recipientHandle}  ${Iso.local(r.createdAt)}  asked ${r.asked}, viewed ${r.viewed}" +
                        (if (r.viewingNow) ", viewing now" else "") + (if (r.revokedAt != null) ", revoked" else "") + where
                    list.addView(Button(this).apply {
                        text = line
                        isAllCaps = false
                        if (r.revokedAt != null) setTextColor(Color.GRAY)
                        setOnClickListener {
                            startActivity(Intent(this@SharesActivity, ShareDetailActivity::class.java).putExtra(ShareDetailActivity.EXTRA_SHARE, r.shareId))
                        }
                    })
                }
                status.text = if (rows.isEmpty()) "Nothing shared yet" else "${rows.count { it.revokedAt == null }} active of ${rows.size}"
            }
        }
    }

    private fun findCode() {
        val code = codeField.text.toString().trim().uppercase()
        if (code.isEmpty()) return
        setStatus("looking up $code")
        executor.execute {
            try {
                val r = app.accounts.withSession { app.accountService.findViewCode(it, code) }
                if (r == null) setStatus("No view with code $code")
                else setStatus("$code: @${r.requesterHandle} at ${Iso.local(r.requestedAt)}, ${r.outcome}" + (r.openedAt?.let { ", opened ${Iso.local(it)}" } ?: ""))
            } catch (e: AccountException) {
                setStatus(if (e.raisedWord == "bad_code") "Not a view code" else "Could not look up (${e.kind.name.lowercase()})")
            } catch (e: Exception) {
                setStatus("Could not look up (${e.javaClass.simpleName})")
            }
        }
    }
}
