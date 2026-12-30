package com.privatevault.app

// The caller's own profile and the lookups (docs/PHASE5A_DESIGN.md
// Section 4.1). The only caller of the profile methods of AccountService.
class ProfileRepository(private val service: AccountService, private val accounts: AccountManager) {

    @Volatile private var cached: Profile? = null

    val own: Profile? get() = cached

    fun clearCache() {
        cached = null
    }

    // The own row from the server, or null when none exists yet.
    fun refreshOwn(): Profile? {
        val p = accounts.withSession { service.ownProfile(it) }
        cached = p
        return p
    }

    fun create(handle: String, displayName: String, publicKey: ByteArray?): Profile {
        val h = Handles.normalize(handle)
        if (!Handles.allowed(h)) throw AccountException(AccountException.Kind.Rejected, null, "handle not allowed")
        val p = accounts.withSession { service.createProfile(it, h, displayName.trim().take(40), publicKey) }
        cached = p
        return p
    }

    fun updateDisplayName(displayName: String): Profile {
        val p = accounts.withSession { service.updateProfile(it, displayName.trim().take(40), null) }
        cached = p
        return p
    }

    // Publishes the key when the row carries a different one. Returns true
    // when a write happened.
    fun publishKey(publicKey: ByteArray): Boolean {
        val current = cached ?: refreshOwn() ?: return false
        if (current.identityPublicKey?.contentEquals(publicKey) == true) return false
        cached = accounts.withSession { service.updateProfile(it, null, publicKey) }
        return true
    }

    fun handleAvailable(handle: String): Boolean {
        val h = Handles.normalize(handle)
        if (!Handles.allowed(h)) return false
        return accounts.withSession { service.handleAvailable(it, h) }
    }

    fun find(handle: String): PeerProfile? {
        val h = Handles.normalize(handle)
        if (!Handles.wellFormed(h)) return null
        return accounts.withSession { service.findProfile(it, h) }
    }
}
