package dev.connect.daemon.desktop

import dev.connect.core.session.crypto.SecretStore
import dev.connect.core.session.crypto.SecretStoreProvider
import dev.connect.daemon.api.OwnerOnlyFiles
import java.nio.file.Files
import java.nio.file.Path
import java.util.ServiceLoader

/**
 * Last-resort store for platforms without an OS keystore wired up (Linux/macOS dev machines): one owner-only file
 * per secret. `connect status` reports this mechanism so nobody mistakes it for DPAPI.
 */
class FileSecretStore(private val dir: Path) : SecretStore {
    override val mechanism = "owner-only files in $dir (no OS keystore on this platform)"

    init { Files.createDirectories(dir); OwnerOnlyFiles.restrict(dir) }

    private fun file(name: String) = dir.resolve(name.replace(Regex("[^A-Za-z0-9._-]"), "_"))
    override fun get(name: String): ByteArray? = file(name).takeIf { Files.exists(it) }?.let { Files.readAllBytes(it) }
    override fun put(name: String, value: ByteArray) = OwnerOnlyFiles.write(file(name), value)
    override fun delete(name: String) { Files.deleteIfExists(file(name)) }
}

object SecretStores {
    /** The best platform store found via [ServiceLoader] (DPAPI on Windows), else [FileSecretStore]. */
    fun forDesktop(home: Path): SecretStore {
        val best = ServiceLoader.load(SecretStoreProvider::class.java).toList()
            .filter { runCatching { it.available() }.getOrDefault(false) }
            .maxByOrNull { it.priority }
        return best?.create(home.resolve("keys")) ?: FileSecretStore(home.resolve("keys"))
    }
}
