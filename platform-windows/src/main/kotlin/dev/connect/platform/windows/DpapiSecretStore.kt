package dev.connect.platform.windows

import com.sun.jna.platform.win32.Crypt32Util
import dev.connect.core.session.crypto.SecretStore
import dev.connect.core.session.crypto.SecretStoreProvider
import java.nio.file.Files
import java.nio.file.Path

/**
 * Windows DPAPI (pairing-crypto.md "Key storage"): each secret is encrypted with the current user's DPAPI key
 * (`CryptProtectData`, CRYPTPROTECT_UI_FORBIDDEN) and only the ciphertext touches disk. Another Windows account —
 * or the same files copied to another machine — cannot decrypt it.
 */
class DpapiSecretStore(private val dir: Path) : SecretStore {
    override val mechanism = "Windows DPAPI (current user)"

    init { Files.createDirectories(dir) }

    private fun file(name: String) = dir.resolve(name.replace(Regex("[^A-Za-z0-9._-]"), "_") + ".dpapi")

    override fun get(name: String): ByteArray? {
        val f = file(name)
        if (!Files.exists(f)) return null
        return Crypt32Util.cryptUnprotectData(Files.readAllBytes(f), ENTROPY, UI_FORBIDDEN, null)
    }

    override fun put(name: String, value: ByteArray) {
        val blob = Crypt32Util.cryptProtectData(value, ENTROPY, UI_FORBIDDEN, "CONNECT $name", null)
        val tmp = file(name).resolveSibling(file(name).fileName.toString() + ".tmp")
        Files.write(tmp, blob)
        Files.move(tmp, file(name), java.nio.file.StandardCopyOption.REPLACE_EXISTING, java.nio.file.StandardCopyOption.ATOMIC_MOVE)
    }

    override fun delete(name: String) { Files.deleteIfExists(file(name)) }

    private companion object {
        val ENTROPY = "dev.connect.keys.v1".toByteArray()
        const val UI_FORBIDDEN = 0x1
    }
}

class DpapiSecretStoreProvider : SecretStoreProvider {
    override val priority = 100
    override fun available() = System.getProperty("os.name").lowercase().contains("win")
    override fun create(dir: Path): SecretStore = DpapiSecretStore(dir)
}
