package com.privatevault.app

import android.content.Context
import android.util.Log
import java.io.File
import java.security.KeyStore

// One-time clean-ups at the first start of a version.
object Upgrades {
    private const val TAG = "PrivateVault"
    private const val PREFS = "privatevault_upgrades"
    private const val K_SERVING_KEY = "serving_key_cleaned"

    // 0.11.0 (docs/PHASE5C1_DESIGN.md Section 8.4): the debug serving key of
    // Stage 5B, its certificate and its Keystore alias go when present.
    fun cleanServingKey(context: Context) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (prefs.getBoolean(K_SERVING_KEY, false)) return
        val dir = File(context.filesDir, "debug")
        var removed = 0
        for (name in listOf("serving_key.bin", "serving_cert.json", "serve_log.txt")) {
            if (File(dir, name).delete()) removed++
        }
        try {
            val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            if (ks.containsAlias("pv_debug_serving")) {
                ks.deleteEntry("pv_debug_serving")
                removed++
            }
        } catch (e: Exception) {
            Log.i(TAG, "upgrade: keystore ${e.javaClass.simpleName}")
        }
        if (removed > 0) Log.i(TAG, "upgrade: serving key remnants removed ($removed)")
        prefs.edit().putBoolean(K_SERVING_KEY, true).apply()
    }
}
