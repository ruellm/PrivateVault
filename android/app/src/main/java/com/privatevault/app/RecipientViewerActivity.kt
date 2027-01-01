package com.privatevault.app

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Gravity
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView

// The received copy on screen (docs/PHASE5C1_DESIGN.md Section 10). The
// bitmap is decoded from the byte array, which is zeroed after; the bitmap
// is erased on Close, on leaving, on a lock, at 5 minutes, and when the
// owner stops the view or the channel is lost. One opening per approval.
class RecipientViewerActivity : Activity(), LockController.Listener {

    companion object {
        private const val TAG = "PrivateVault"
        private const val TIMER_MS = 1000L
    }

    private val main = Handler(Looper.getMainLooper())
    private val app: PvApp by lazy { PvApp.of(this) }
    private val lock: LockController get() = app.lock
    private lateinit var photo: PhotoView
    private lateinit var label: TextView
    private lateinit var timerText: TextView
    private var bitmap: Bitmap? = null
    private var session: RequestSession? = null
    private val stop: (String) -> Unit = { reason -> main.post { close(if (reason == "lost") "lost" else "stopped") } }
    private var closed = false
    private var openedAt = 0L
    private val timer = object : Runnable {
        override fun run() {
            if (closed) return
            val left = Sessions.VIEW_LIMIT_MS - (System.currentTimeMillis() - openedAt)
            if (left <= 0) {
                close("limit")
                return
            }
            timerText.text = "${left / 60000}:${"%02d".format((left / 1000) % 60)}"
            main.postDelayed(this, TIMER_MS)
        }
    }

    override fun onLockStateChanged(state: LockState) {
        if (state != LockState.UNLOCKED) close("locked")
    }

    override fun onUserInteraction() {
        super.onUserInteraction()
        lock.touch()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.setFlags(WindowManager.LayoutParams.FLAG_SECURE, WindowManager.LayoutParams.FLAG_SECURE)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) window.setHideOverlayWindows(true)
        val handoff = ViewBridge.take()
        if (handoff == null || lock.state != LockState.UNLOCKED) {
            finish()
            return
        }
        val copy = handoff.copy
        session = handoff.session
        lock.addListener(this)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.BLACK)
        }
        val frame = FrameLayout(this)
        photo = PhotoView(this)
        label = TextView(this).apply {
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
        }
        frame.addView(photo, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        frame.addView(label, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        root.addView(frame, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        timerText = TextView(this).apply {
            setTextColor(Color.LTGRAY)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setPadding(24, 0, 0, 0)
        }
        row.addView(timerText)
        row.addView(Button(this).apply { text = "Close"; setOnClickListener { close("closed") } })
        root.addView(row)
        setContentView(root)
        val b = try {
            ShareCopy.decodeForScreen(copy, resources.displayMetrics.widthPixels, resources.displayMetrics.heightPixels)
        } catch (e: Exception) {
            Log.i(TAG, "viewer: decode ${e.javaClass.simpleName}")
            null
        } finally {
            copy.fill(0)
        }
        if (b == null) {
            label.text = "The copy could not be shown"
            session?.closed()
            closed = true
            return
        }
        bitmap = b
        photo.setPhoto(b, 0)
        openedAt = System.currentTimeMillis()
        session?.opened()
        Log.i(TAG, "viewer: opened ${b.width}x${b.height}")
        session?.viewerStop = stop
        main.post(timer)
        val hold = ViewBridge.holdMs
        if (hold > 0) main.postDelayed({ close("hold") }, hold)
    }

    override fun onStart() {
        super.onStart()
        lock.holdIdle("viewer")
    }

    override fun onStop() {
        lock.releaseIdle("viewer")
        close("left")
        super.onStop()
    }

    override fun onDestroy() {
        close("destroyed")
        if (this::photo.isInitialized) lock.removeListener(this)
        session?.let { if (it.viewerStop === stop) it.viewerStop = null }
        super.onDestroy()
    }

    private fun close(reason: String) {
        if (closed) return
        closed = true
        main.removeCallbacks(timer)
        Log.i(TAG, "viewer: closed ($reason) after ${if (openedAt > 0) System.currentTimeMillis() - openedAt else 0} ms")
        session?.closed()
        if (this::photo.isInitialized) photo.setPhoto(null, 0)
        PhotoLoader.dispose(bitmap)
        bitmap = null
        if (!isFinishing) finish()
    }
}
