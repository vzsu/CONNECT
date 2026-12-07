package dev.connect.core.session.crypto

import java.util.concurrent.ConcurrentHashMap

/**
 * OS secure store for private key material (pairing-crypto.md "Key storage").
 *
 * Implementations: Android Keystore-wrapped (platform-android), Windows DPAPI (platform-windows),
 * in-memory (tests). Never SharedPreferences, never plain files, never the TOML config.
 */
interface SecretStore {
    /** Human-readable mechanism, reported by `connect status` so the owner knows what protects the keys. */
    val mechanism: String
    fun get(name: String): ByteArray?
    fun put(name: String, value: ByteArray)
    fun delete(name: String)
}

class InMemorySecretStore : SecretStore {
    override val mechanism = "in-memory (tests only)"
    private val m = ConcurrentHashMap<String, ByteArray>()
    override fun get(name: String) = m[name]?.copyOf()
    override fun put(name: String, value: ByteArray) { m[name] = value.copyOf() }
    override fun delete(name: String) { m.remove(name) }
}

/** The node's keys, loaded from (or created in) the [SecretStore]. */
class KeyRing(private val store: SecretStore) {
    val identity: Identity = store.get(IDENTITY)?.let { Identity.fromPrivate(it) }
        ?: Identity.generate().also { store.put(IDENTITY, it.privateKey) }

    fun adminKey(): SigningKey? = store.get(ADMIN)?.let { SigningKey(it) }

    fun createAdminKey(): SigningKey = SigningKey.generate().also { store.put(ADMIN, it.privateKey) }

    /** Panic: a new admin key — every grant signed with the old one stops verifying at once. */
    fun rotateAdminKey(): SigningKey = createAdminKey()

    companion object {
        const val IDENTITY = "identity.x25519"
        const val ADMIN = "admin.ed25519"
    }
}

/**
 * Platform secret stores are found with [java.util.ServiceLoader] so the daemon never compiles against a platform
 * module (dependency inversion, overview.md): platform-windows registers DPAPI; the daemon falls back to an
 * owner-only file when nothing better is available and says so in `connect status`.
 */
interface SecretStoreProvider {
    /** Higher wins when several are available. */
    val priority: Int
    fun available(): Boolean
    fun create(dir: java.nio.file.Path): SecretStore
}
