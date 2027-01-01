package com.privatevault.app

import android.util.Base64
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import javax.net.ssl.HttpsURLConnection

// AccountService over the Supabase Auth and Postgrest REST endpoints with
// the platform HttpsURLConnection (D-052). This is the only class in the
// app that opens a network connection. Error messages carry the HTTP status
// and the Supabase error code; never a token, a body, or an address.
open class SupabaseHttpAccountService(private val baseUrl: String, private val apiKey: String) : AccountService {

    companion object {
        const val CONNECT_TIMEOUT_MS = 5000
        const val READ_TIMEOUT_MS = 15000
        private const val PROFILE_COLUMNS = "user_id,handle,display_name,identity_public_key,key_updated_at,plan,created_at"
    }

    protected class Response(val status: Int, val body: String) {
        fun json(): JSONObject = try {
            JSONObject(body)
        } catch (e: JSONException) {
            throw AccountException(AccountException.Kind.Protocol, null, "status $status: body is not a JSON object")
        }

        fun jsonArray(): JSONArray = try {
            JSONArray(body)
        } catch (e: JSONException) {
            throw AccountException(AccountException.Kind.Protocol, null, "status $status: body is not a JSON array")
        }
    }

    private fun configured() {
        if (baseUrl.isEmpty() || apiKey.isEmpty()) {
            throw AccountException(AccountException.Kind.NotConfigured, null, "account service not configured")
        }
    }

    // One HTTPS request. Throws Offline for any transport failure and maps
    // error statuses to AccountException kinds; a 2xx comes back as is.
    protected fun request(method: String, path: String, bearer: String?, body: String?, prefer: String? = null): Response {
        val r = exchange(method, path, bearer, body, prefer)
        if (r.status in 200..299) return r
        throw mapError(r.status, r.body)
    }

    // The same request with every status handed back; the functions answer
    // 404, 410 and 429 as outcomes, not errors.
    protected fun exchange(method: String, path: String, bearer: String?, body: String?, prefer: String? = null): Response {
        configured()
        val conn = try {
            URL(baseUrl + path).openConnection() as HttpURLConnection
        } catch (e: IOException) {
            throw AccountException(AccountException.Kind.Offline, null, "cannot open connection")
        }
        if (conn !is HttpsURLConnection && !baseUrl.startsWith("http://127.0.0.1")) {
            throw AccountException(AccountException.Kind.Protocol, null, "not an https url")
        }
        try {
            conn.connectTimeout = CONNECT_TIMEOUT_MS
            conn.readTimeout = READ_TIMEOUT_MS
            conn.requestMethod = method
            conn.setRequestProperty("apikey", apiKey)
            conn.setRequestProperty("Accept", "application/json")
            if (bearer != null) conn.setRequestProperty("Authorization", "Bearer $bearer")
            if (prefer != null) conn.setRequestProperty("Prefer", prefer)
            if (body != null) {
                conn.setRequestProperty("Content-Type", "application/json")
                conn.doOutput = true
                conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            }
            val status = conn.responseCode
            val stream = if (status >= 400) conn.errorStream else conn.inputStream
            val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
            return Response(status, text)
        } catch (e: IOException) {
            throw AccountException(AccountException.Kind.Offline, null, "network: ${e.javaClass.simpleName}")
        } finally {
            conn.disconnect()
        }
    }

    // Supabase error bodies: Postgrest {code, message, details, hint}, Auth
    // {error_code, msg} or {error, error_description}. Only the code travels.
    private fun mapError(status: Int, text: String): AccountException {
        var code: String? = null
        var raised: String? = null
        try {
            val o = JSONObject(text)
            code = when {
                o.has("code") && o.get("code") is String -> o.getString("code")
                o.has("error_code") -> o.getString("error_code")
                o.has("error") && o.get("error") is String -> o.getString("error")
                else -> null
            }
            // A server function that refused (Stage 5C1, D-090): the message
            // is one word, safe to carry.
            if (code == "P0001") raised = o.optString("message", "").take(32)
        } catch (e: JSONException) {
        }
        val kind = when {
            status == 401 -> AccountException.Kind.Unauthorized
            code == "23505" -> AccountException.Kind.Conflict
            code == "23514" || code == "42501" || code == "23502" || code == "22P02" -> AccountException.Kind.Rejected
            code == "P0001" -> AccountException.Kind.Rejected
            status == 403 -> AccountException.Kind.Rejected
            status == 409 -> AccountException.Kind.Conflict
            status >= 500 -> AccountException.Kind.Unavailable
            status == 400 || status == 422 -> AccountException.Kind.Rejected
            else -> AccountException.Kind.Protocol
        }
        if (raised != null) return AccountException(kind, code, raised)
        return AccountException(kind, code, "status $status" + (if (code != null) " code $code" else ""))
    }

    private fun sessionOf(o: JSONObject): Session {
        val access = o.optString("access_token", "")
        val refresh = o.optString("refresh_token", "")
        val expiresIn = o.optLong("expires_in", 3600L)
        val user = o.optJSONObject("user")
        val id = user?.optString("id", "") ?: ""
        if (access.isEmpty() || refresh.isEmpty() || id.isEmpty()) {
            throw AccountException(AccountException.Kind.Protocol, null, "session fields missing")
        }
        return Session(access, refresh, System.currentTimeMillis() + expiresIn * 1000L, id)
    }

    override fun signInWithGoogleIdToken(idToken: String, rawNonce: String): Session {
        val body = JSONObject().put("provider", "google").put("id_token", idToken).put("nonce", rawNonce)
        return sessionOf(request("POST", "/auth/v1/token?grant_type=id_token", null, body.toString()).json())
    }

    override fun refresh(session: Session): Session {
        val body = JSONObject().put("refresh_token", session.refreshToken)
        return sessionOf(request("POST", "/auth/v1/token?grant_type=refresh_token", null, body.toString()).json())
    }

    override fun signOut(session: Session) {
        request("POST", "/auth/v1/logout?scope=global", session.accessToken, "")
    }

    private fun keyOf(o: JSONObject): ByteArray? {
        if (o.isNull("identity_public_key")) return null
        val b = try {
            Base64.decode(o.getString("identity_public_key"), Base64.DEFAULT)
        } catch (e: IllegalArgumentException) {
            throw AccountException(AccountException.Kind.Protocol, null, "public key is not base64")
        }
        if (b.size != NativeBridge.IDENTITY_PUBLIC_BYTES) {
            throw AccountException(AccountException.Kind.Protocol, null, "public key has ${b.size} bytes")
        }
        return b
    }

    private fun textOrNull(o: JSONObject, name: String): String? = if (o.isNull(name)) null else o.getString(name)

    private fun profileOf(o: JSONObject): Profile = try {
        Profile(
            o.getString("user_id"), o.getString("handle"), o.optString("display_name", ""), keyOf(o),
            textOrNull(o, "key_updated_at"), o.optString("plan", "free"), o.optString("created_at", "")
        )
    } catch (e: JSONException) {
        throw AccountException(AccountException.Kind.Protocol, null, "profile fields missing")
    }

    private fun peerOf(o: JSONObject): PeerProfile = try {
        PeerProfile(o.getString("user_id"), o.getString("handle"), o.optString("display_name", ""), keyOf(o), textOrNull(o, "key_updated_at"))
    } catch (e: JSONException) {
        throw AccountException(AccountException.Kind.Protocol, null, "lookup fields missing")
    }

    override fun ownProfile(session: Session): Profile? {
        val rows = request("GET", "/rest/v1/profiles?select=$PROFILE_COLUMNS", session.accessToken, null).jsonArray()
        if (rows.length() == 0) return null
        if (rows.length() > 1) throw AccountException(AccountException.Kind.Protocol, null, "${rows.length()} own rows")
        return profileOf(rows.getJSONObject(0))
    }

    private fun encodeKey(publicKey: ByteArray): String = Base64.encodeToString(publicKey, Base64.NO_WRAP)

    override fun createProfile(session: Session, handle: String, displayName: String, publicKey: ByteArray?): Profile {
        val body = JSONObject().put("user_id", session.userId).put("handle", handle).put("display_name", displayName)
        if (publicKey != null) body.put("identity_public_key", encodeKey(publicKey))
        val rows = request("POST", "/rest/v1/profiles?select=$PROFILE_COLUMNS", session.accessToken, body.toString(), "return=representation").jsonArray()
        if (rows.length() != 1) throw AccountException(AccountException.Kind.Protocol, null, "insert returned ${rows.length()} rows")
        return profileOf(rows.getJSONObject(0))
    }

    override fun updateProfile(session: Session, displayName: String?, publicKey: ByteArray?): Profile {
        val body = JSONObject()
        if (displayName != null) body.put("display_name", displayName)
        if (publicKey != null) body.put("identity_public_key", encodeKey(publicKey))
        val rows = request(
            "PATCH", "/rest/v1/profiles?user_id=eq.${session.userId}&select=$PROFILE_COLUMNS",
            session.accessToken, body.toString(), "return=representation"
        ).jsonArray()
        if (rows.length() != 1) throw AccountException(AccountException.Kind.Protocol, null, "update returned ${rows.length()} rows")
        return profileOf(rows.getJSONObject(0))
    }

    override fun handleAvailable(session: Session, handle: String): Boolean {
        val body = JSONObject().put("handle", handle)
        val text = request("POST", "/rest/v1/rpc/handle_available", session.accessToken, body.toString()).body.trim()
        return when (text) {
            "true" -> true
            "false" -> false
            else -> throw AccountException(AccountException.Kind.Protocol, null, "handle_available did not return a boolean")
        }
    }

    override fun findProfile(session: Session, handle: String): PeerProfile? {
        val body = JSONObject().put("handle", handle)
        val rows = request("POST", "/rest/v1/rpc/find_profile", session.accessToken, body.toString()).jsonArray()
        if (rows.length() == 0) return null
        if (rows.length() > 1) throw AccountException(AccountException.Kind.Protocol, null, "${rows.length()} rows for one handle")
        return peerOf(rows.getJSONObject(0))
    }

    // Stage 5B (docs/PHASE5B_DESIGN.md Sections 7 and 8).

    override fun profileById(session: Session, userId: String): PeerProfile? {
        val body = JSONObject().put("user_id", userId)
        val rows = request("POST", "/rest/v1/rpc/profile_by_id", session.accessToken, body.toString()).jsonArray()
        if (rows.length() == 0) return null
        if (rows.length() > 1) throw AccountException(AccountException.Kind.Protocol, null, "${rows.length()} rows for one id")
        return peerOf(rows.getJSONObject(0))
    }

    override fun registerDevice(session: Session, token: String) {
        request("POST", "/rest/v1/rpc/register_device", session.accessToken, JSONObject().put("token", token).toString())
    }

    // No representation asked for: the token column has no client grant.
    override fun removeDevice(session: Session) {
        request("DELETE", "/rest/v1/devices?user_id=eq.${session.userId}", session.accessToken, null, "count=exact")
    }

    override fun turnCredentials(session: Session): List<IceServerSpec> {
        val o = request("POST", "/functions/v1/turn-credentials", session.accessToken, "{}").json()
        val arr = o.optJSONArray("iceServers") ?: throw AccountException(AccountException.Kind.Protocol, null, "iceServers missing")
        val out = ArrayList<IceServerSpec>()
        for (i in 0 until arr.length()) {
            val s = arr.getJSONObject(i)
            val urlsJson = s.optJSONArray("urls") ?: continue
            val urls = ArrayList<String>()
            for (j in 0 until urlsJson.length()) urls.add(urlsJson.getString(j))
            if (urls.isEmpty()) continue
            out.add(IceServerSpec(urls, textOrNull(s, "username"), textOrNull(s, "credential")))
        }
        return out
    }

    // Stage 5C1 (docs/PHASE5C1_DESIGN.md Sections 5.3 and 6).

    private fun rpc(session: Session, name: String, args: JSONObject = JSONObject()): Response =
        request("POST", "/rest/v1/rpc/$name", session.accessToken, args.toString())

    private fun rpcRows(session: Session, name: String, args: JSONObject = JSONObject()): JSONArray = rpc(session, name, args).jsonArray()

    // A function returning one text value comes back as a JSON string.
    private fun rpcWord(session: Session, name: String, args: JSONObject = JSONObject()): String {
        val text = rpc(session, name, args).body.trim()
        return if (text.length >= 2 && text.startsWith("\"") && text.endsWith("\"")) text.substring(1, text.length - 1) else text
    }

    private fun rpcInt(session: Session, name: String, args: JSONObject = JSONObject()): Int {
        val text = rpc(session, name, args).body.trim()
        return text.toIntOrNull() ?: throw AccountException(AccountException.Kind.Protocol, null, "$name did not return a number")
    }

    private fun optKey(o: JSONObject, name: String): ByteArray? {
        if (o.isNull(name)) return null
        val b = try { Base64.decode(o.getString(name), Base64.DEFAULT) } catch (e: IllegalArgumentException) { return null }
        return if (b.size == NativeBridge.IDENTITY_PUBLIC_BYTES) b else null
    }

    private fun requestOf(o: JSONObject, id: String?): RequestRow = try {
        RequestRow(
            id ?: o.getString("id"), o.getString("share_id"), textOrNull(o, "owner_id"), o.getString("requester_id"), o.getString("requester_handle"),
            o.getString("requested_at"), textOrNull(o, "delivered_at"), textOrNull(o, "answered_at"), textOrNull(o, "sent_at"), textOrNull(o, "opened_at"),
            textOrNull(o, "closed_at"), o.getString("outcome"), o.optInt("repeat_count", 0), o.optInt("attempts", 0), o.optInt("push_count", 1),
            textOrNull(o, "view_code"), textOrNull(o, "sid"), if (o.isNull("request_ts")) null else o.getLong("request_ts"), textOrNull(o, "request_sig"),
            o.optBoolean("closed_by_owner", false)
        )
    } catch (e: JSONException) {
        throw AccountException(AccountException.Kind.Protocol, null, "request fields missing")
    }

    private fun requests(rows: JSONArray): List<RequestRow> = (0 until rows.length()).map { requestOf(rows.getJSONObject(it), null) }

    override fun createShare(session: Session, handle: String): ShareCreated {
        val rows = rpcRows(session, "create_share", JSONObject().put("handle", handle))
        if (rows.length() != 1) throw AccountException(AccountException.Kind.Protocol, null, "create_share returned ${rows.length()} rows")
        val o = rows.getJSONObject(0)
        return try {
            ShareCreated(o.getString("share_id"), o.getString("recipient_id"), o.getString("recipient_handle"), optKey(o, "recipient_key"),
                textOrNull(o, "key_updated_at"), o.getString("contact_state"), o.optBoolean("contact_new", false))
        } catch (e: JSONException) {
            throw AccountException(AccountException.Kind.Protocol, null, "create_share fields missing")
        }
    }

    override fun answerContact(session: Session, other: String, answer: String): String =
        rpcWord(session, "answer_contact", JSONObject().put("other", other).put("answer", answer))

    override fun myContacts(session: Session): List<ContactRow> {
        val rows = rpcRows(session, "my_contacts")
        return (0 until rows.length()).map { i ->
            val o = rows.getJSONObject(i)
            ContactRow(o.getString("other_id"), o.getString("other_handle"), o.getString("state"), o.optBoolean("requested_by_me", false),
                o.optString("created_at", ""), o.optString("updated_at", ""))
        }
    }

    override fun myShares(session: Session): List<ShareRow> {
        val rows = rpcRows(session, "my_shares")
        return (0 until rows.length()).map { i ->
            val o = rows.getJSONObject(i)
            ShareRow(o.getString("share_id"), o.getString("recipient_id"), o.getString("recipient_handle"), o.getString("created_at"), textOrNull(o, "revoked_at"),
                o.optInt("asked", 0), o.optInt("viewed", 0), textOrNull(o, "last_request_at"), o.optBoolean("viewing_now", false))
        }
    }

    override fun sharedWithMe(session: Session): List<SharedWithMe> {
        val rows = rpcRows(session, "shared_with_me")
        return (0 until rows.length()).map { i ->
            val o = rows.getJSONObject(i)
            SharedWithMe(o.getString("share_id"), o.getString("owner_id"), o.getString("owner_handle"), optKey(o, "owner_key"), textOrNull(o, "key_updated_at"), o.getString("created_at"))
        }
    }

    override fun myRequests(session: Session, share: String): List<RequestRow> = requests(rpcRows(session, "my_requests", JSONObject().put("share", share)))

    override fun myPendingRequests(session: Session): List<RequestRow> = requests(rpcRows(session, "my_pending_requests"))

    override fun requestState(session: Session, request: String): RequestRow? {
        val rows = rpcRows(session, "request_state", JSONObject().put("request", request))
        if (rows.length() == 0) return null
        return requestOf(rows.getJSONObject(0), request)
    }

    override fun findViewCode(session: Session, code: String): ViewCodeRow? {
        val rows = rpcRows(session, "find_view_code", JSONObject().put("code", code))
        if (rows.length() == 0) return null
        val o = rows.getJSONObject(0)
        return ViewCodeRow(o.getString("request_id"), o.getString("share_id"), o.getString("requester_handle"), o.getString("requested_at"),
            textOrNull(o, "opened_at"), textOrNull(o, "closed_at"), o.getString("outcome"))
    }

    override fun revokeShare(session: Session, share: String): Int = rpcInt(session, "revoke_share", JSONObject().put("share", share))

    override fun revokeAllShares(session: Session): Int = rpcInt(session, "revoke_all_shares")

    override fun reportReceipt(session: Session, request: String): String = rpcWord(session, "report_receipt", JSONObject().put("request", request))

    override fun answerRequest(session: Session, request: String, answer: String): AnswerResult {
        val rows = rpcRows(session, "answer_request", JSONObject().put("request", request).put("answer", answer))
        if (rows.length() != 1) throw AccountException(AccountException.Kind.Protocol, null, "answer_request returned ${rows.length()} rows")
        val o = rows.getJSONObject(0)
        return AnswerResult(o.optString("status", ""), textOrNull(o, "view_code"), textOrNull(o, "requester_id"), textOrNull(o, "requester_handle"), textOrNull(o, "sid"))
    }

    override fun cancelRequest(session: Session, request: String): String = rpcWord(session, "cancel_request", JSONObject().put("request", request))

    override fun reportSent(session: Session, request: String): String = rpcWord(session, "report_sent", JSONObject().put("request", request))

    override fun reportOpened(session: Session, request: String): String = rpcWord(session, "report_opened", JSONObject().put("request", request))

    override fun reportClosed(session: Session, request: String, word: String): String =
        rpcWord(session, "report_closed", JSONObject().put("request", request).put("word", word))

    // request-view: every status is an outcome except 401, which is the
    // session's business. Bodies carry words and a request id, nothing else.
    private fun function(session: Session, body: JSONObject): FunctionResult {
        val r = exchange("POST", "/functions/v1/request-view", session.accessToken, body.toString())
        if (r.status == 401) throw mapError(r.status, r.body)
        var error = ""
        var requestId: String? = null
        var statusWord = ""
        try {
            val o = JSONObject(r.body)
            error = o.optString("error", "")
            requestId = textOrNull(o, "request")
            statusWord = o.optString("status", "")
        } catch (e: JSONException) {
        }
        if (r.status != 200 && error.isEmpty()) error = "http_${r.status}"
        val retry = if (r.status == 429) 60 else 0
        return FunctionResult(r.status, error, requestId, statusWord, retry)
    }

    override fun viewRequest(session: Session, share: String, sid: String, ts: Long, sig: String): FunctionResult =
        function(session, JSONObject().put("action", "request").put("share", share).put("sid", sid).put("ts", ts).put("sig", sig))

    override fun viewRepush(session: Session, request: String): FunctionResult =
        function(session, JSONObject().put("action", "repush").put("request", request))

    override fun viewRetry(session: Session, request: String, sid: String): FunctionResult =
        function(session, JSONObject().put("action", "retry").put("request", request).put("sid", sid))

    override fun viewCancel(session: Session, request: String): FunctionResult =
        function(session, JSONObject().put("action", "cancel").put("request", request))

    override fun viewShared(session: Session, share: String): FunctionResult =
        function(session, JSONObject().put("action", "shared").put("share", share))
}
