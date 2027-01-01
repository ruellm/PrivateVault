package com.privatevault.app

import android.util.Base64
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONObject
import org.junit.Assume.assumeTrue

// The email test users (D-058) for the server tests, signed in once per
// process, and raw requests with the status handed back. A and B are
// required; C, the outsider of Stage 5C1, is optional. Nothing here prints a
// token, an address or a credential.
class RawServer(url: String, key: String) : SupabaseHttpAccountService(url, key) {
    class Raw(val status: Int, val body: String) {
        fun json(): JSONObject = try { JSONObject(body) } catch (e: Exception) { JSONObject() }
        // The PostgREST error code in the body, or "".
        val code: String get() = json().optString("code", "")
    }

    fun raw(method: String, path: String, bearer: String?, body: String?, prefer: String? = null): Raw {
        val r = exchange(method, path, bearer, body, prefer)
        return Raw(r.status, r.body)
    }

    fun signInWithPassword(email: String, password: String): Session {
        val body = JSONObject().put("email", email).put("password", password)
        val o = request("POST", "/auth/v1/token?grant_type=password", null, body.toString()).json()
        val user = o.getJSONObject("user")
        return Session(o.getString("access_token"), o.getString("refresh_token"),
            System.currentTimeMillis() + o.optLong("expires_in", 3600L) * 1000L, user.getString("id"))
    }
}

object TestUsers {
    private var done = false
    var configured = false
        private set
    lateinit var server: RawServer
    lateinit var a: Session
    lateinit var b: Session
    var c: Session? = null
        private set

    private fun arg(name: String): String {
        val b64 = InstrumentationRegistry.getArguments().getString(name + "_B64") ?: return ""
        return String(Base64.decode(b64, Base64.DEFAULT), Charsets.UTF_8)
    }

    @Synchronized
    fun ensure() {
        if (!done) {
            done = true
            val userA = arg("TEST_USER_A"); val passA = arg("TEST_PASSWORD_A")
            val userB = arg("TEST_USER_B"); val passB = arg("TEST_PASSWORD_B")
            configured = BuildConfig.SUPABASE_URL.isNotEmpty() && userA.isNotEmpty() && passA.isNotEmpty() && userB.isNotEmpty() && passB.isNotEmpty()
            if (configured) {
                server = RawServer(BuildConfig.SUPABASE_URL, BuildConfig.SUPABASE_ANON_KEY)
                a = server.signInWithPassword(userA, passA)
                b = server.signInWithPassword(userB, passB)
                val userC = arg("TEST_USER_C"); val passC = arg("TEST_PASSWORD_C")
                if (userC.isNotEmpty() && passC.isNotEmpty()) c = server.signInWithPassword(userC, passC)
            }
        }
        assumeTrue("no test users in the instrumentation arguments (D-058)", configured)
    }

    // The outsider, or the test is skipped.
    fun ensureC(): Session {
        ensure()
        assumeTrue("no test user C in the instrumentation arguments", c != null)
        return c!!
    }
}
