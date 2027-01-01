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

// "Shared with me" (docs/PHASE5C1_DESIGN.md Section 10): contact requests
// from others with Accept, Decline and Block, the shares others made for
// this account, and the contacts with Block or Unblock. Refreshed on start
// and on a new_share push.
class InboxActivity : Activity(), LockController.Listener {

    private val executor = Executors.newSingleThreadExecutor { r -> Thread(r, "pv-inbox-screen") }
    private val main = Handler(Looper.getMainLooper())
    private val app: PvApp by lazy { PvApp.of(this) }
    private val lock: LockController get() = app.lock
    private lateinit var list: LinearLayout
    private lateinit var status: TextView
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
        root.addView(TextView(this).apply { textSize = 18f; text = "Shared with me" })
        list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(ScrollView(this).apply {
            addView(list)
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
        })
        status = TextView(this)
        root.addView(status)
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        row.addView(Button(this).apply { text = "Refresh"; setOnClickListener { refresh() } })
        row.addView(Button(this).apply { text = "Back"; setOnClickListener { finish() } })
        root.addView(row)
        setContentView(root)
    }

    override fun onStart() {
        super.onStart()
        started = true
        if (routeIfLocked()) return
        app.newShareListener = { refresh() }
        refresh()
    }

    override fun onStop() {
        started = false
        if (app.newShareListener != null) app.newShareListener = null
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
            val contacts: List<ContactRow>
            val shares: List<SharedWithMe>
            try {
                contacts = app.accounts.withSession { app.accountService.myContacts(it) }
                shares = app.accounts.withSession { app.accountService.sharedWithMe(it) }
            } catch (e: Exception) {
                setStatus("Could not load (${(e as? AccountException)?.kind?.name?.lowercase() ?: e.javaClass.simpleName})")
                return@execute
            }
            // Owner keys of the shares go into the record on first sight (8.7).
            for (s in shares) {
                val k = s.ownerKey ?: continue
                if (app.shareRecord.contact(s.ownerId) == null) app.shareRecord.putContact(s.ownerId, s.ownerHandle, k)
            }
            main.post { if (!isFinishing) show(contacts, shares) }
        }
    }

    private fun show(contacts: List<ContactRow>, shares: List<SharedWithMe>) {
        list.removeAllViews()
        val asks = contacts.filter { it.state == "pending" && !it.requestedByMe }
        if (asks.isNotEmpty()) {
            list.addView(TextView(this).apply { text = "Contact requests" })
            for (c in asks) {
                list.addView(TextView(this).apply { text = "@${c.otherHandle} wants to share with you" })
                val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
                for (a in listOf("accept", "decline", "block")) {
                    row.addView(Button(this).apply {
                        text = a.replaceFirstChar { it.uppercase() }
                        setOnClickListener { answer(c.otherId, c.otherHandle, a) }
                    })
                }
                list.addView(row)
            }
        }
        list.addView(TextView(this).apply { text = "Shares" })
        if (shares.isEmpty()) list.addView(TextView(this).apply { text = "Nothing shared with you" })
        for (s in shares) {
            list.addView(Button(this).apply {
                text = "@${s.ownerHandle}  ${Iso.local(s.createdAt)}"
                isAllCaps = false
                setOnClickListener {
                    startActivity(Intent(this@InboxActivity, RequestActivity::class.java).putExtra(RequestActivity.EXTRA_SHARE, s.shareId))
                }
            })
        }
        val others = contacts.filter { !(it.state == "pending" && !it.requestedByMe) }
        if (others.isNotEmpty()) {
            list.addView(TextView(this).apply { text = "Contacts" })
            for (c in others) {
                val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
                row.addView(TextView(this).apply {
                    text = "@${c.otherHandle}  ${c.state}"
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                })
                val a = if (c.state == "blocked") "unblock" else "block"
                row.addView(Button(this).apply {
                    text = a.replaceFirstChar { it.uppercase() }
                    setOnClickListener { answer(c.otherId, c.otherHandle, a) }
                })
                list.addView(row)
            }
        }
        status.text = "${asks.size} requests, ${shares.size} shares"
    }

    private fun answer(userId: String, handle: String, action: String) {
        setStatus("$action @$handle")
        executor.execute {
            try {
                val word = if (action == "block") app.shares.block(userId) else app.shares.answerContact(userId, action)
                if (action == "block") {
                    val cur = RequestSessions.current
                    if (cur != null && cur.share.ownerId == userId) cur.cancel()
                }
                setStatus("@$handle: $word")
            } catch (e: Shares.Refused) {
                setStatus("Refused (${e.word})")
            } catch (e: Exception) {
                setStatus("Could not answer (${(e as? AccountException)?.kind?.name?.lowercase() ?: e.javaClass.simpleName})")
            }
            main.post { if (!isFinishing) refresh() }
        }
    }
}
