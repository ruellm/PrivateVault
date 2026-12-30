package com.privatevault.app

import android.content.Context
import android.util.Log
import com.google.firebase.FirebaseApp
import com.google.firebase.messaging.FirebaseMessaging
import java.security.MessageDigest
import java.util.concurrent.Executors

// Owns the FCM registration token (Stage 5B, docs/PHASE5B_DESIGN.md
// Section 8.3): registers it for the signed-in user through register_device,
// again when it changes, and removes the row at sign-out. The token itself
// is never logged; a hash of the last registered token is kept so a restart
// does not repeat the call.
class DeviceRegistry(private val context: Context, private val service: AccountService, private val accounts: AccountManager) {

    companion object {
        const val TAG = "PrivateVault"
        private const val PREFS = "privatevault_device"
        private const val K_REGISTERED = "registered_hash"
    }

    private val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "pv-device") }
    private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    val configured: Boolean get() = FirebaseApp.getApps(context).isNotEmpty()

    // After sign-in and at process start: fetch the token and register it
    // unless this token is already on record for this install.
    fun register(force: Boolean = false) {
        if (!accounts.signedIn) return
        if (!configured) {
            Log.i(TAG, "device: push not configured")
            return
        }
        FirebaseMessaging.getInstance().token.addOnCompleteListener { task ->
            if (!task.isSuccessful) {
                Log.i(TAG, "device: token unavailable (${task.exception?.javaClass?.simpleName})")
                return@addOnCompleteListener
            }
            val token = task.result ?: return@addOnCompleteListener
            worker.execute { registerToken(token, force) }
        }
    }

    fun onNewToken(token: String) {
        if (!accounts.signedIn) return
        worker.execute { registerToken(token, force = true) }
    }

    private fun registerToken(token: String, force: Boolean) {
        val hash = hashOf(token)
        if (!force && prefs.getString(K_REGISTERED, null) == hash) return
        try {
            accounts.withSession { service.registerDevice(it, token) }
            prefs.edit().putString(K_REGISTERED, hash).apply()
            Log.i(TAG, "device: registered")
        } catch (e: AccountException) {
            Log.i(TAG, "device: register failed (${e.kind})")
        }
    }

    // Before sign-out: the row goes; a failure is logged and does not stop
    // the sign-out. Blocking.
    fun remove() {
        prefs.edit().remove(K_REGISTERED).apply()
        if (!accounts.signedIn) return
        try {
            accounts.withSession { service.removeDevice(it) }
            Log.i(TAG, "device: removed")
        } catch (e: AccountException) {
            Log.i(TAG, "device: remove failed (${e.kind})")
        }
    }

    private fun hashOf(token: String): String =
        MessageDigest.getInstance("SHA-256").digest(token.toByteArray(Charsets.UTF_8)).copyOf(8).joinToString("") { "%02x".format(it) }
}
