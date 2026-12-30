package com.privatevault.app

import android.app.Activity
import android.os.CancellationSignal
import android.util.Base64
import android.util.Log
import androidx.credentials.CredentialManager
import androidx.credentials.CredentialManagerCallback
import androidx.credentials.CustomCredential
import androidx.credentials.GetCredentialRequest
import androidx.credentials.GetCredentialResponse
import androidx.credentials.exceptions.GetCredentialException
import com.google.android.libraries.identity.googleid.GetGoogleIdOption
import com.google.android.libraries.identity.googleid.GoogleIdTokenCredential
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

// The account session of the process (docs/PHASE5A_DESIGN.md Section 4):
// sign-in through Credential Manager and the ID token exchange, the saved
// session, refresh on expiry, sign-out. Never touches the vault. Logs carry
// outcomes and status codes only.
class AccountManager(private val service: AccountService, private val store: SessionStore) {

    companion object {
        const val TAG = "PrivateVault"
        const val SIGN_IN_WAIT_S = 300L
        const val REFRESH_MARGIN_MS = 60_000L
    }

    class SignInFailed(message: String) : Exception(message)

    @Volatile private var current: Session? = store.load()
    // The given name Google reported at the last sign-in, offered as the
    // default display name; never written anywhere.
    @Volatile var suggestedDisplayName: String? = null
        private set
    private val callbackExecutor = Executors.newSingleThreadExecutor { r -> Thread(r, "pv-credential") }

    val session: Session? get() = current
    val signedIn: Boolean get() = current != null

    // One sign-in: nonce, the Credential Manager sheet over the activity,
    // the exchange, the save. Blocking; not for the main thread.
    fun signIn(activity: Activity, webClientId: String): Session {
        if (webClientId.isEmpty()) throw AccountException(AccountException.Kind.NotConfigured, null, "no web client id")
        val rawBytes = ByteArray(32)
        SecureRandom().nextBytes(rawBytes)
        val rawNonce = Base64.encodeToString(rawBytes, Base64.NO_WRAP or Base64.URL_SAFE or Base64.NO_PADDING)
        val hashedNonce = sha256Hex(rawNonce)
        val option = GetGoogleIdOption.Builder()
            .setFilterByAuthorizedAccounts(false)
            .setServerClientId(webClientId)
            .setNonce(hashedNonce)
            .build()
        val request = GetCredentialRequest.Builder().addCredentialOption(option).build()
        val latch = CountDownLatch(1)
        var response: GetCredentialResponse? = null
        var failure: GetCredentialException? = null
        CredentialManager.create(activity).getCredentialAsync(
            activity, request, CancellationSignal(), callbackExecutor,
            object : CredentialManagerCallback<GetCredentialResponse, GetCredentialException> {
                override fun onResult(result: GetCredentialResponse) {
                    response = result
                    latch.countDown()
                }

                override fun onError(e: GetCredentialException) {
                    failure = e
                    latch.countDown()
                }
            }
        )
        if (!latch.await(SIGN_IN_WAIT_S, TimeUnit.SECONDS)) throw SignInFailed("google sign-in timed out")
        failure?.let { throw SignInFailed("google sign-in ${it.javaClass.simpleName}") }
        val c = response?.credential ?: throw SignInFailed("no credential")
        if (c !is CustomCredential || c.type != GoogleIdTokenCredential.TYPE_GOOGLE_ID_TOKEN_CREDENTIAL) {
            throw SignInFailed("unexpected credential type ${c.type}")
        }
        val google = GoogleIdTokenCredential.createFrom(c.data)
        val s = service.signInWithGoogleIdToken(google.idToken, rawNonce)
        suggestedDisplayName = google.givenName ?: google.displayName
        store.save(s)
        current = s
        Log.i(TAG, "account: signed in")
        return s
    }

    // Runs block with a live session: refreshes first when the bearer is
    // about to expire, and once more after an Unauthorized. A failed refresh
    // signs out locally.
    fun <T> withSession(block: (Session) -> T): T {
        var s = current ?: throw AccountException(AccountException.Kind.Unauthorized, null, "signed out")
        if (s.expiresWithin(REFRESH_MARGIN_MS)) s = refresh(s)
        return try {
            block(s)
        } catch (e: AccountException) {
            if (e.kind != AccountException.Kind.Unauthorized) throw e
            block(refresh(s))
        }
    }

    private fun refresh(s: Session): Session {
        val fresh = try {
            service.refresh(s)
        } catch (e: AccountException) {
            if (e.kind == AccountException.Kind.Unauthorized || e.kind == AccountException.Kind.Rejected) {
                Log.i(TAG, "account: refresh refused (${e.message}), signed out")
                clearLocal()
            }
            throw e
        }
        store.save(fresh)
        current = fresh
        return fresh
    }

    // Sign-out: the server is told when reachable; the local session goes
    // either way.
    fun signOut() {
        val s = current
        if (s != null) {
            try {
                service.signOut(s)
            } catch (e: AccountException) {
                Log.i(TAG, "account: logout call failed (${e.kind}), local sign-out only")
            }
        }
        clearLocal()
        Log.i(TAG, "account: signed out")
    }

    fun clearLocal() {
        current = null
        suggestedDisplayName = null
        store.clear()
    }

    // Erase of the vault: the session and its Keystore key go too.
    fun destroy() {
        current = null
        suggestedDisplayName = null
        store.destroy()
    }

    // Test seam: adopt a session obtained another way.
    fun adopt(s: Session) {
        store.save(s)
        current = s
    }

    private fun sha256Hex(s: String): String =
        MessageDigest.getInstance("SHA-256").digest(s.toByteArray(Charsets.US_ASCII)).joinToString("") { "%02x".format(it) }
}
