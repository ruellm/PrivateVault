package com.privatevault.app

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputFilter
import android.text.InputType
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.util.concurrent.Executors

// Share one photo with a person (docs/PHASE5C1_DESIGN.md Section 4.1): a
// contact from the record or a typed handle. The changed-key question of
// Section 8.7 is asked here before create_share.
class ShareActivity : Activity(), LockController.Listener {

    companion object {
        const val EXTRA_ID = "id"
    }

    private val executor = Executors.newSingleThreadExecutor { r -> Thread(r, "pv-share") }
    private val main = Handler(Looper.getMainLooper())
    private val app: PvApp by lazy { PvApp.of(this) }
    private val lock: LockController get() = app.lock
    private lateinit var handleField: EditText
    private lateinit var status: TextView
    private lateinit var shareButton: Button
    private lateinit var keyChanged: LinearLayout
    private lateinit var keyChangedText: TextView
    private var hex = ""
    private var pendingHandle = ""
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
        hex = intent?.getStringExtra(EXTRA_ID) ?: ""
        if (hex.length != 32 || hex.any { it !in "0123456789abcdef" }) {
            finish()
            return
        }
        lock.addListener(this)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24, 24, 24, 24)
        }
        root.addView(TextView(this).apply { textSize = 18f; text = "Share this photo" })
        if (!app.accounts.signedIn) {
            root.addView(TextView(this).apply { text = "Sign in first" })
            setContentView(root)
            return
        }
        val contacts = app.shareRecord.contacts().sortedBy { it.handle }
        if (contacts.isNotEmpty()) {
            root.addView(TextView(this).apply { text = "People you shared with before" })
            val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            for (c in contacts) {
                list.addView(Button(this).apply {
                    text = "@${c.handle}"
                    setOnClickListener { handleField.setText(c.handle); share() }
                })
            }
            root.addView(ScrollView(this).apply {
                addView(list)
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
            })
        }
        root.addView(TextView(this).apply { text = "Or type a handle" })
        handleField = EditText(this).apply {
            hint = "handle"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
            val lower = InputFilter { source, start, end, _, _, _ -> source.subSequence(start, end).toString().lowercase() }
            filters = arrayOf(InputFilter.LengthFilter(21), lower)
        }
        root.addView(handleField)
        shareButton = Button(this).apply { text = "Share"; setOnClickListener { share() } }
        root.addView(shareButton)
        keyChanged = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            keyChangedText = TextView(this@ShareActivity)
            addView(keyChangedText)
            val row = LinearLayout(this@ShareActivity).apply { orientation = LinearLayout.HORIZONTAL }
            row.addView(Button(this@ShareActivity).apply {
                text = "Continue"
                setOnClickListener { keyChanged.visibility = View.GONE; create(pendingHandle, true) }
            })
            row.addView(Button(this@ShareActivity).apply {
                text = "Cancel"
                setOnClickListener { keyChanged.visibility = View.GONE; setStatus("Not shared"); shareButton.isEnabled = true }
            })
            addView(row)
        }
        root.addView(keyChanged)
        status = TextView(this)
        root.addView(status)
        root.addView(Button(this).apply { text = "Back"; setOnClickListener { finish() } })
        setContentView(root)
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
        if (this::handleField.isInitialized) lock.removeListener(this)
        executor.shutdown()
        super.onDestroy()
    }

    private fun setStatus(text: String) {
        main.post { if (!isFinishing) status.text = text }
    }

    private fun share() {
        val h = Handles.normalize(handleField.text.toString())
        if (!Handles.wellFormed(h)) {
            setStatus("Type a handle of 3 to 20 letters, digits or underscores")
            return
        }
        create(h, false)
    }

    private fun create(handle: String, acceptNewKey: Boolean) {
        pendingHandle = handle
        shareButton.isEnabled = false
        setStatus("Sharing with @$handle")
        executor.execute {
            try {
                val created = app.shares.create(handle, hex, acceptNewKey)
                val state = when (created.contactState) {
                    "pending" -> if (created.contactNew) "They are asked to accept you first." else "Their answer to your contact request is still pending."
                    "accepted" -> ""
                    else -> "Contact state ${created.contactState}."
                }
                setStatus(("Shared with @${created.recipientHandle} (${created.shareId.take(8)}). $state").trim() + notificationNote())
            } catch (e: Shares.KeyChanged) {
                main.post {
                    if (isFinishing) return@post
                    keyChangedText.text = "The key of @${e.handle} has changed. Continue only if you know why (new phone or reinstall)"
                    keyChanged.visibility = View.VISIBLE
                    status.text = ""
                }
                return@execute
            } catch (e: Shares.Refused) {
                setStatus(when (e.word) {
                    "not_available" -> "Not available"
                    "pending_contact" -> "One share is already waiting for @$handle to accept you"
                    "limit" -> "Limit reached"
                    "no_profile" -> "Pick a handle for your account first"
                    else -> "Refused (${e.word})"
                })
            } catch (e: AccountException) {
                setStatus(when (e.kind) {
                    AccountException.Kind.Offline -> "Offline"
                    AccountException.Kind.Unauthorized -> "Signed out, sign in again"
                    else -> "Could not share (${e.kind.name.lowercase()})"
                })
            } catch (e: Exception) {
                setStatus("Could not share (${e.javaClass.simpleName})")
            }
            main.post { if (!isFinishing) shareButton.isEnabled = true }
        }
    }

    // Brief Section 7: said once per install when notifications are off.
    private fun notificationNote(): String {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return ""
        if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) return ""
        val prefs = getSharedPreferences("privatevault_share", MODE_PRIVATE)
        if (prefs.getBoolean("notice_shown", false)) return ""
        prefs.edit().putBoolean("notice_shown", true).apply()
        return " Requests will appear when you open the app."
    }
}
