package com.privatevault.app

import android.util.Base64
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.BeforeClass
import org.junit.Test
import org.junit.runner.RunWith
import java.security.SecureRandom

// Test-only extension of the account service (D-058): password sign-in for
// the two email test users, and raw requests for the policy checks. Lives in
// androidTest only; the app has no password path.
class TestAccountService(url: String, key: String) : SupabaseHttpAccountService(url, key) {
    fun signInWithPassword(email: String, password: String): Session {
        val body = JSONObject().put("email", email).put("password", password)
        val o = request("POST", "/auth/v1/token?grant_type=password", null, body.toString()).json()
        val user = o.getJSONObject("user")
        return Session(o.getString("access_token"), o.getString("refresh_token"),
            System.currentTimeMillis() + o.optLong("expires_in", 3600L) * 1000L, user.getString("id"))
    }

    // Every row the policy lets the bearer see.
    fun selectProfiles(bearer: String?): JSONArray =
        request("GET", "/rest/v1/profiles?select=user_id,handle", bearer, null).jsonArray()

    // Raw lookup: the JSON as the function returns it.
    fun rawFind(session: Session, handle: String): JSONArray =
        request("POST", "/rest/v1/rpc/find_profile", session.accessToken, JSONObject().put("handle", handle).toString()).jsonArray()

    // Update of an arbitrary row with an arbitrary body; the rows the policy let through.
    fun rawPatch(session: Session, targetUserId: String, body: JSONObject): JSONArray =
        request("PATCH", "/rest/v1/profiles?user_id=eq.$targetUserId&select=user_id", session.accessToken, body.toString(), "return=representation").jsonArray()

    fun rawRpc(bearer: String?, name: String, handle: String): String =
        request("POST", "/rest/v1/rpc/$name", bearer, JSONObject().put("handle", handle).toString()).body

    // Email sign-up with the publishable key, as anyone holding the APK could try.
    fun rawSignUp(email: String, password: String): String =
        request("POST", "/auth/v1/signup", null, JSONObject().put("email", email).put("password", password).toString()).body
}

// T2 against the real project (docs/PHASE5A_DESIGN.md Section 10): two
// email test users from the instrumentation arguments; skipped with the
// reason when they are absent. Handles are fixed so reruns reuse the rows.
// Nothing printed names an address or a token.
@RunWith(AndroidJUnit4::class)
class AccountServiceTest {

    companion object {
        const val HANDLE_A = "t2_user_a"
        const val HANDLE_B = "t2_user_b"
        lateinit var service: TestAccountService
        lateinit var a: Session
        lateinit var b: Session
        var configured = false

        private fun arg(name: String): String {
            val b64 = InstrumentationRegistry.getArguments().getString(name + "_B64") ?: return ""
            return String(Base64.decode(b64, Base64.DEFAULT), Charsets.UTF_8)
        }

        @BeforeClass
        @JvmStatic
        fun signInBoth() {
            val userA = arg("TEST_USER_A"); val passA = arg("TEST_PASSWORD_A")
            val userB = arg("TEST_USER_B"); val passB = arg("TEST_PASSWORD_B")
            configured = BuildConfig.SUPABASE_URL.isNotEmpty() && userA.isNotEmpty() && passA.isNotEmpty() && userB.isNotEmpty() && passB.isNotEmpty()
            if (!configured) return
            service = TestAccountService(BuildConfig.SUPABASE_URL, BuildConfig.SUPABASE_ANON_KEY)
            a = service.signInWithPassword(userA, passA)
            b = service.signInWithPassword(userB, passB)
            // Rows survive between runs: create when missing.
            if (service.ownProfile(a) == null) service.createProfile(a, HANDLE_A, "T2 user A", randomKey())
            if (service.ownProfile(b) == null) service.createProfile(b, HANDLE_B, "T2 user B", null)
        }

        fun randomKey(): ByteArray = ByteArray(32).also { SecureRandom().nextBytes(it) }
    }

    private fun needServer() = assumeTrue("no test users in the instrumentation arguments (D-058)", configured)

    private fun expectKind(kind: AccountException.Kind, block: () -> Unit) {
        try {
            block()
            fail("expected $kind")
        } catch (e: AccountException) {
            assertEquals("got ${e.kind} (${e.message})", kind, e.kind)
        }
    }

    @Test
    fun directSelectReturnsOnlyTheOwnRow() {
        needServer()
        for (s in listOf(a, b)) {
            val rows = service.selectProfiles(s.accessToken)
            assertEquals(1, rows.length())
            assertEquals(s.userId, rows.getJSONObject(0).getString("user_id"))
        }
        val own = service.ownProfile(a)!!
        assertEquals(HANDLE_A, own.handle)
        assertEquals(a.userId, own.userId)
        assertEquals("free", own.plan)
    }

    // The Before User Created hook (0002_signup_hook.sql) refuses every
    // sign-up but Google while "Allow new users to sign up" is on.
    @Test
    fun emailSignUpIsRefusedByTheHook() {
        needServer()
        val address = "pv-hook-" + Integer.toHexString(SecureRandom().nextInt()) + "@example.com"
        val password = "Hook-" + Integer.toHexString(SecureRandom().nextInt()) + "-" + Integer.toHexString(SecureRandom().nextInt())
        try {
            service.rawSignUp(address, password)
            fail("email sign-up went through")
        } catch (e: AccountException) {
            assertEquals("got ${e.kind} (${e.message})", AccountException.Kind.Rejected, e.kind)
        }
        // The address does not exist afterwards: a password sign-in is refused too.
        expectKind(AccountException.Kind.Rejected) { service.signInWithPassword(address, password) }
    }

    @Test
    fun anonGetsNothing() {
        needServer()
        expectKind(AccountException.Kind.Unauthorized) { service.selectProfiles(null) }
        expectKind(AccountException.Kind.Unauthorized) { service.rawRpc(null, "find_profile", HANDLE_A) }
        expectKind(AccountException.Kind.Unauthorized) { service.rawRpc(null, "handle_available", "zzz_free") }
    }

    @Test
    fun handlesAreUniqueAndRulesHold() {
        needServer()
        // B inserting A's handle: a unique violation (the handle or the row key).
        expectKind(AccountException.Kind.Conflict) { service.createProfile(b, HANDLE_A, "x", null) }
        // A reserved handle is refused by the check before any index.
        expectKind(AccountException.Kind.Rejected) { service.createProfile(b, "admin", "x", null) }
        // Availability: taken, reserved, malformed, fresh.
        assertFalse(service.handleAvailable(b, HANDLE_A))
        assertFalse(service.handleAvailable(b, "support"))
        assertFalse(service.handleAvailable(b, "Bad Handle"))
        assertFalse(service.handleAvailable(b, "ab"))
        val fresh = "t2fresh" + Integer.toHexString(SecureRandom().nextInt()).takeLast(8)
        assertTrue(service.handleAvailable(b, fresh))
        // The client-side rules agree.
        assertTrue(Handles.allowed("ruell_01"))
        assertFalse(Handles.allowed("privatevault"))
        assertFalse(Handles.allowed("Ruell"))
        assertEquals("ruell", Handles.normalize(" @Ruell "))
    }

    @Test
    fun lookupReturnsPublicFieldsOnly() {
        needServer()
        val peer = service.findProfile(b, HANDLE_A)!!
        assertEquals(HANDLE_A, peer.handle)
        assertEquals(a.userId, peer.userId)
        assertNotNull(peer.identityPublicKey)
        assertEquals(32, peer.identityPublicKey!!.size)
        val raw = service.rawFind(b, HANDLE_A)
        assertEquals(1, raw.length())
        val keys = raw.getJSONObject(0).keys().asSequence().toSet()
        assertEquals(setOf("user_id", "handle", "display_name", "identity_public_key", "key_updated_at"), keys)
        assertNull(service.findProfile(b, "t2_nobody_here"))
        assertEquals(0, service.rawFind(a, "nope").length())
    }

    @Test
    fun otherUsersRowCannotBeWritten() {
        needServer()
        val before = service.findProfile(b, HANDLE_A)!!.displayName
        // The policy hides A's row from B: zero rows updated, nothing returned.
        assertEquals(0, service.rawPatch(b, a.userId, JSONObject().put("display_name", "hijacked")).length())
        assertEquals(before, service.findProfile(b, HANDLE_A)!!.displayName)
        // Columns the client may not write, on the own row.
        expectKind(AccountException.Kind.Rejected) { service.rawPatch(a, a.userId, JSONObject().put("plan", "premium")) }
        expectKind(AccountException.Kind.Rejected) { service.rawPatch(a, a.userId, JSONObject().put("handle", "t2_user_a2")) }
        expectKind(AccountException.Kind.Rejected) { service.rawPatch(a, a.userId, JSONObject().put("key_updated_at", "2020-01-01T00:00:00Z")) }
        assertEquals("free", service.ownProfile(a)!!.plan)
        assertEquals(HANDLE_A, service.ownProfile(a)!!.handle)
    }

    @Test
    fun ownRowUpdatesAndKeyTimeFollowsTheKey() {
        needServer()
        val name = "T2 user A " + (System.currentTimeMillis() % 1000)
        val p = service.updateProfile(a, name, null)
        assertEquals(name, p.displayName)
        val t0 = p.keyUpdatedAt
        assertNotNull(t0)
        // The same key again: the time does not move.
        val same = service.updateProfile(a, null, p.identityPublicKey)
        assertEquals(t0, same.keyUpdatedAt)
        // A new key: the time moves and the lookup shows the new key.
        val fresh = randomKey()
        val changed = service.updateProfile(a, null, fresh)
        assertArrayEquals(fresh, changed.identityPublicKey)
        assertNotEquals(t0, changed.keyUpdatedAt)
        assertArrayEquals(fresh, service.findProfile(b, HANDLE_A)!!.identityPublicKey)
        // B has no key yet: the time is null until one is published.
        val ownB = service.ownProfile(b)!!
        if (ownB.identityPublicKey == null) assertNull(ownB.keyUpdatedAt)
        // A malformed key is refused.
        expectKind(AccountException.Kind.Rejected) { service.updateProfile(a, null, ByteArray(31)) }
    }

    @Test
    fun refreshAndSignOut() {
        needServer()
        val s = service.signInWithPassword(arg("TEST_USER_B"), arg("TEST_PASSWORD_B"))
        val fresh = service.refresh(s)
        assertNotEquals(s.refreshToken, fresh.refreshToken)
        assertEquals(s.userId, fresh.userId)
        assertNotNull(service.ownProfile(fresh))
        service.signOut(fresh)
        // The refresh token is revoked by the logout; the bearer lives to its expiry.
        expectKind(AccountException.Kind.Rejected) { service.refresh(fresh) }
        // A wrong bearer is refused.
        expectKind(AccountException.Kind.Unauthorized) { service.ownProfile(Session("not.a.token", "x", Long.MAX_VALUE, b.userId)) }
    }

    // No server at all: every call reports Offline, and a manager over the
    // dead service keeps its session (no local sign-out on a network error).
    // Needs no test users; a refused local port stands in for radios off.
    @Test
    fun offlineIsReportedAsOffline() {
        val dead = SupabaseHttpAccountService("https://127.0.0.1:9", "none")
        expectKind(AccountException.Kind.Offline) { dead.signInWithGoogleIdToken("x", "y") }
        val s = Session("tok", "ref", System.currentTimeMillis() + 3_600_000L, "00000000-0000-0000-0000-000000000000")
        expectKind(AccountException.Kind.Offline) { dead.ownProfile(s) }
        expectKind(AccountException.Kind.Offline) { dead.handleAvailable(s, "zzz_free") }
        expectKind(AccountException.Kind.Offline) { dead.refresh(s) }
        val store = SessionStore(InstrumentationRegistry.getInstrumentation().targetContext)
        store.destroy()
        val manager = AccountManager(dead, store)
        manager.adopt(s)
        expectKind(AccountException.Kind.Offline) { manager.withSession { dead.ownProfile(it) } }
        assertTrue(manager.signedIn)
        store.destroy()
    }

    @Test
    fun managerRefreshesAndFailsClosed() {
        needServer()
        val store = SessionStore(InstrumentationRegistry.getInstrumentation().targetContext)
        store.destroy()
        val manager = AccountManager(service, store)
        assertFalse(manager.signedIn)
        val s = service.signInWithPassword(arg("TEST_USER_B"), arg("TEST_PASSWORD_B"))
        // An expired bearer time forces a refresh before the call.
        manager.adopt(Session(s.accessToken, s.refreshToken, System.currentTimeMillis() - 1, s.userId))
        val own = manager.withSession { service.ownProfile(it) }
        assertEquals(HANDLE_B, own!!.handle)
        assertTrue(manager.session!!.expiresAtMs > System.currentTimeMillis())
        // A dead refresh token signs the manager out.
        manager.adopt(Session("dead", "dead-refresh", System.currentTimeMillis() - 1, s.userId))
        try {
            manager.withSession { service.ownProfile(it) }
            fail("expected a failure")
        } catch (e: AccountException) {
        }
        assertFalse(manager.signedIn)
        assertNull(store.load())
        manager.signOut()
        store.destroy()
    }
}
