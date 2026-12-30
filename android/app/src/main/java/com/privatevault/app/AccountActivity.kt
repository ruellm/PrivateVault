package com.privatevault.app

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.InputFilter
import android.text.InputType
import android.text.TextWatcher
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.util.concurrent.Executors

// The account screens (docs/PHASE5A_DESIGN.md Section 7): the handle picker
// after the first sign-in, the account panel, and the lookup by exact handle.
// Platform views built in code, FLAG_SECURE, one worker thread. Reachable
// only while the vault is unlocked and the user is signed in. Nothing shown
// here is a token or an address.
class AccountActivity : Activity(), LockController.Listener {

    companion object {
        const val EXTRA_MODE = "mode"
        const val MODE_PANEL = "panel"
        const val MODE_PICKER = "picker"
        const val MODE_FIND = "find"
        private const val CHECK_DELAY_MS = 400L
    }

    private val executor = Executors.newSingleThreadExecutor { r -> Thread(r, "pv-account") }
    private val main = Handler(Looper.getMainLooper())
    private val app: PvApp by lazy { PvApp.of(this) }
    private val lock: LockController get() = app.lock
    private lateinit var status: TextView
    private lateinit var root: LinearLayout
    private var started = false
    private var checkSeq = 0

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
        if (!app.accounts.signedIn) {
            finish()
            return
        }
        lock.addListener(this)
        root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24, 24, 24, 24)
        }
        status = TextView(this)
        setContentView(ScrollView(this).apply { addView(root) })
        when (intent.getStringExtra(EXTRA_MODE) ?: MODE_PANEL) {
            MODE_PICKER -> picker()
            MODE_FIND -> find()
            else -> panel()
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
        lock.removeListener(this)
        executor.shutdown()
        super.onDestroy()
    }

    private fun label(text: String): TextView = TextView(this).apply { this.text = text }

    private fun handleField(): EditText = EditText(this).apply {
        hint = "handle, 3 to 20 of a-z 0-9 _"
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
        val lower = InputFilter { source, start, end, _, _, _ -> source.subSequence(start, end).toString().lowercase() }
        filters = arrayOf(InputFilter.LengthFilter(21), lower)
    }

    private fun nameField(initial: String?): EditText = EditText(this).apply {
        hint = "display name"
        setText(initial ?: "")
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        filters = arrayOf(InputFilter.LengthFilter(40))
    }

    private fun setStatus(text: String) {
        main.post { status.text = text }
    }

    private fun describe(e: Exception): String = when (e) {
        is AccountException -> when (e.kind) {
            AccountException.Kind.Offline -> "offline"
            AccountException.Kind.Unauthorized -> "signed out, sign in again"
            AccountException.Kind.Conflict -> "taken, pick another"
            AccountException.Kind.Rejected -> "not allowed (${e.code ?: e.message})"
            AccountException.Kind.Unavailable -> "account service unavailable"
            AccountException.Kind.NotConfigured -> "not configured"
            AccountException.Kind.Protocol -> "unexpected reply (${e.message})"
        }
        is IllegalStateException -> e.message ?: "vault not open"
        else -> "${e.javaClass.simpleName}: ${e.message}"
    }

    private fun work(block: () -> Unit) {
        executor.execute {
            try {
                block()
            } catch (e: Exception) {
                setStatus(describe(e))
            }
        }
    }

    // First sign-in: choose a handle. The identity key is created here so the
    // row carries the public key from the start.
    private fun picker() {
        root.addView(label("Pick your handle. Other users find you by it; your email is never shown."))
        val handle = handleField()
        val availability = TextView(this)
        val name = nameField(app.accounts.suggestedDisplayName)
        val create = Button(this).apply { text = "Create" }
        root.addView(handle)
        root.addView(availability)
        root.addView(label("Display name"))
        root.addView(name)
        root.addView(create)
        root.addView(status)
        handle.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                val h = Handles.normalize(s?.toString() ?: "")
                val seq = ++checkSeq
                if (!Handles.wellFormed(h)) {
                    availability.text = if (h.isEmpty()) "" else "invalid"
                    return
                }
                if (!Handles.allowed(h)) {
                    availability.text = "not allowed"
                    return
                }
                availability.text = "checking"
                main.postDelayed({
                    if (seq != checkSeq) return@postDelayed
                    executor.execute {
                        val text = try {
                            if (app.profiles.handleAvailable(h)) "available" else "taken or not allowed"
                        } catch (e: Exception) {
                            describe(e)
                        }
                        main.post { if (seq == checkSeq) availability.text = text }
                    }
                }, CHECK_DELAY_MS)
            }
        })
        create.setOnClickListener {
            val h = Handles.normalize(handle.text.toString())
            val n = name.text.toString()
            setStatus("creating")
            work {
                val pk = app.identityKeys.ensure()
                val p = app.profiles.create(h, n, pk)
                setStatus("created @${p.handle}")
                main.post {
                    startActivity(Intent(this, AccountActivity::class.java).putExtra(EXTRA_MODE, MODE_PANEL))
                    finish()
                }
            }
        }
    }

    private fun panel() {
        val lines = TextView(this)
        val name = nameField(app.profiles.own?.displayName)
        val save = Button(this).apply { text = "Save name" }
        val find = Button(this).apply { text = "Find user" }
        val signOut = Button(this).apply { text = "Sign out" }
        root.addView(lines)
        root.addView(label("Display name"))
        root.addView(name)
        root.addView(save)
        root.addView(find)
        root.addView(signOut)
        root.addView(status)
        fun render(p: Profile?) {
            main.post {
                if (p == null) {
                    lines.text = "no profile yet"
                    return@post
                }
                lines.text = "handle @${p.handle}\nplan ${p.plan}\nkey ${IdentityKeys.fingerprint(p.identityPublicKey)}" +
                    "\nthis device ${IdentityKeys.fingerprint(app.identityKeys.publicKeyOrNull())}"
                if (name.text.isEmpty()) name.setText(p.displayName)
            }
        }
        render(app.profiles.own)
        work {
            val p = app.profiles.refreshOwn()
            if (p == null) {
                main.post {
                    startActivity(Intent(this, AccountActivity::class.java).putExtra(EXTRA_MODE, MODE_PICKER))
                    finish()
                }
                return@work
            }
            val pk = app.identityKeys.ensure()
            if (app.profiles.publishKey(pk)) setStatus("key published")
            render(app.profiles.own)
        }
        save.setOnClickListener {
            val n = name.text.toString()
            setStatus("saving")
            work {
                render(app.profiles.updateDisplayName(n))
                setStatus("saved")
            }
        }
        find.setOnClickListener {
            startActivity(Intent(this, AccountActivity::class.java).putExtra(EXTRA_MODE, MODE_FIND))
        }
        signOut.setOnClickListener {
            setStatus("signing out")
            work {
                app.devices.remove()
                app.accounts.signOut()
                app.profiles.clearCache()
                main.post { finish() }
            }
        }
    }

    // Lookup by exact handle: one field, one button, one result.
    private fun find() {
        root.addView(label("Find a user by their exact handle"))
        val handle = handleField()
        val go = Button(this).apply { text = "Find" }
        val result = TextView(this)
        root.addView(handle)
        root.addView(go)
        root.addView(result)
        root.addView(status)
        go.setOnClickListener {
            val h = Handles.normalize(handle.text.toString())
            if (!Handles.wellFormed(h)) {
                result.text = "invalid handle"
                return@setOnClickListener
            }
            result.text = "looking up"
            work {
                val p = app.profiles.find(h)
                main.post {
                    result.text = if (p == null) "no such user" else
                        "@${p.handle}\n${p.displayName}\nkey ${IdentityKeys.fingerprint(p.identityPublicKey)}"
                }
            }
        }
    }
}
