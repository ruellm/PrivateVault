package com.privatevault.app

import android.util.Base64
import android.util.Log
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

// The encrypted share record shares.pvo (docs/PHASE5C1_DESIGN.md Section 9):
// which share points at which object, the recipients' and owners' keys, the
// revokes not yet told to the server, and the notice flag. Loaded at unlock,
// written after every change, dropped at lock. The JSON bytes are zeroed
// after each write. Logs carry counts and status words.
class ShareRecord(private val vaults: VaultSession) {

    companion object {
        const val TAG = "PrivateVault"
        const val NAME = "shares"
        const val VERSION = 1
        private const val HEADER_BYTES = 16
        private val MAGIC = "PVSHARE1".toByteArray(Charsets.US_ASCII)
    }

    class Contact(val user: String, var handle: String, var key: ByteArray, val since: Long)

    class Share(val id: String, val objectHex: String, val to: String, val created: Long, var revoked: Boolean, var revokePending: Boolean)

    private val gate = Any()
    private var loaded = false
    private val contacts = LinkedHashMap<String, Contact>()
    private val shares = LinkedHashMap<String, Share>()
    private var noticeShown = false

    val isLoaded: Boolean get() = synchronized(gate) { loaded }

    // Reads the record of the open vault. Returns false when the vault has
    // none (a fresh vault or a lost record); the caller then writes an empty
    // one after revoke_all_shares (D-093). A damaged record is treated as
    // absent and logged.
    fun load(): Boolean {
        synchronized(gate) {
            val vault = vaults.vault ?: throw IllegalStateException("vault not open")
            clear()
            val bytes = try {
                vault.recordLoad(NAME)
            } catch (e: Vault.CoreException) {
                Log.i(TAG, "share record: load ${NativeBridge.nativeErrorName(e.code)}")
                null
            }
            loaded = true
            if (bytes == null) return false
            try {
                parse(bytes)
            } catch (e: JSONException) {
                Log.i(TAG, "share record: malformed, starting empty")
                clear()
                loaded = true
                return false
            } finally {
                bytes.fill(0)
            }
            Log.i(TAG, "share record: ${shares.size} shares, ${contacts.size} contacts")
            return true
        }
    }

    // Lock: the in-memory copy goes.
    fun drop() {
        synchronized(gate) { clear() }
    }

    private fun clear() {
        contacts.clear()
        shares.clear()
        noticeShown = false
        loaded = false
    }

    private fun parse(bytes: ByteArray) {
        if (bytes.size < HEADER_BYTES) throw JSONException("short")
        for (i in MAGIC.indices) if (bytes[i] != MAGIC[i]) throw JSONException("magic")
        val version = (bytes[8].toInt() and 0xff) or ((bytes[9].toInt() and 0xff) shl 8)
        if (version != VERSION) throw JSONException("version")
        val o = JSONObject(String(bytes, HEADER_BYTES, bytes.size - HEADER_BYTES, Charsets.UTF_8))
        val cs = o.optJSONArray("contacts") ?: JSONArray()
        for (i in 0 until cs.length()) {
            val c = cs.getJSONObject(i)
            val key = Base64.decode(c.getString("key"), Base64.DEFAULT)
            if (key.size != NativeBridge.IDENTITY_PUBLIC_BYTES) continue
            contacts[c.getString("user")] = Contact(c.getString("user"), c.getString("handle"), key, c.optLong("since", 0))
        }
        val ss = o.optJSONArray("shares") ?: JSONArray()
        for (i in 0 until ss.length()) {
            val s = ss.getJSONObject(i)
            shares[s.getString("id")] = Share(s.getString("id"), s.getString("object"), s.getString("to"), s.optLong("created", 0),
                s.optBoolean("revoked", false), s.optBoolean("revokePending", false))
        }
        noticeShown = o.optBoolean("noticeShown", false)
    }

    private fun encode(): ByteArray {
        val o = JSONObject().put("v", VERSION)
        val cs = JSONArray()
        for (c in contacts.values) cs.put(JSONObject().put("user", c.user).put("handle", c.handle).put("key", Base64.encodeToString(c.key, Base64.NO_WRAP)).put("since", c.since))
        val ss = JSONArray()
        for (s in shares.values) ss.put(JSONObject().put("id", s.id).put("object", s.objectHex).put("to", s.to).put("created", s.created).put("revoked", s.revoked).put("revokePending", s.revokePending))
        o.put("contacts", cs).put("shares", ss).put("noticeShown", noticeShown)
        val json = o.toString().toByteArray(Charsets.UTF_8)
        val out = ByteArray(HEADER_BYTES + json.size)
        System.arraycopy(MAGIC, 0, out, 0, MAGIC.size)
        out[8] = (VERSION and 0xff).toByte()
        out[9] = ((VERSION shr 8) and 0xff).toByte()
        System.arraycopy(json, 0, out, HEADER_BYTES, json.size)
        json.fill(0)
        return out
    }

    // Writes the record. Called under the gate after every change.
    private fun store() {
        val vault = vaults.vault ?: throw IllegalStateException("vault not open")
        val bytes = encode()
        try {
            vault.recordStore(NAME, bytes)
        } finally {
            bytes.fill(0)
        }
    }

    // An empty record, for a vault that had none (after revoke_all_shares).
    fun storeEmpty() {
        synchronized(gate) {
            if (!loaded) clear()
            loaded = true
            store()
        }
    }

    private fun need() {
        if (!loaded) throw IllegalStateException("share record not loaded")
    }

    fun contact(user: String): Contact? = synchronized(gate) { contacts[user] }

    fun contacts(): List<Contact> = synchronized(gate) { contacts.values.toList() }

    // Records or updates a contact's key and handle.
    fun putContact(user: String, handle: String, key: ByteArray) {
        synchronized(gate) {
            need()
            val c = contacts[user]
            if (c == null) contacts[user] = Contact(user, handle, key.copyOf(), System.currentTimeMillis())
            else { c.handle = handle; c.key = key.copyOf() }
            store()
        }
    }

    fun addShare(id: String, objectHex: String, to: String) {
        synchronized(gate) {
            need()
            shares[id] = Share(id, objectHex, to, System.currentTimeMillis(), false, false)
            store()
        }
    }

    fun share(id: String): Share? = synchronized(gate) { shares[id] }

    fun shares(): List<Share> = synchronized(gate) { shares.values.toList() }

    fun sharesOfObject(objectHex: String): List<Share> = synchronized(gate) { shares.values.filter { it.objectHex == objectHex && !it.revoked } }

    fun sharesTo(user: String): List<Share> = synchronized(gate) { shares.values.filter { it.to == user && !it.revoked } }

    // Marks a share revoked with the server still to be told.
    fun markRevoked(id: String) {
        synchronized(gate) {
            need()
            val s = shares[id] ?: return
            s.revoked = true
            s.revokePending = true
            store()
        }
    }

    fun clearRevokePending(id: String) {
        synchronized(gate) {
            need()
            val s = shares[id] ?: return
            if (!s.revokePending) return
            s.revokePending = false
            store()
        }
    }

    fun pendingRevokes(): List<Share> = synchronized(gate) { shares.values.filter { it.revokePending } }

    // The share id prefix a scripted action named, or null.
    fun findByPrefix(prefix: String): Share? = synchronized(gate) {
        val m = shares.values.filter { it.id.startsWith(prefix.lowercase()) }
        if (m.size == 1) m[0] else null
    }

    fun noticeShown(): Boolean = synchronized(gate) { noticeShown }

    fun setNoticeShown() {
        synchronized(gate) {
            need()
            if (noticeShown) return
            noticeShown = true
            store()
        }
    }
}
