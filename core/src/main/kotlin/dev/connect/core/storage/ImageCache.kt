package dev.connect.core.storage

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest

/**
 * The image cache notifications, media and calls share (notifications-media-calls.md "Icon and artwork caching").
 *
 * Keyed by content hash, stored as files in a plugin's [dir], capped at [maxBytes] in total (least recently used goes
 * first) and [maxItemBytes] per image. The sender announces a hash and the receiver asks for the bytes only when
 * [has] says no, so a second notification from the same app — or the same album — sends no image bytes at all.
 *
 * Hashes arrive from peers, so every hash is validated before it touches the filesystem: lowercase hex of SHA-256,
 * nothing else. Bytes from a peer are only stored under the hash they actually have ([putVerified]).
 */
class ImageCache(private val dir: Path, private val maxBytes: Long = DEFAULT_MAX_BYTES, val maxItemBytes: Int = DEFAULT_MAX_ITEM_BYTES) {
    private val lock = Any()

    init {
        Files.createDirectories(dir)
    }

    fun has(hash: String): Boolean = valid(hash) && Files.isRegularFile(fileOf(hash))

    /** The bytes for [hash], or null. Marks the entry as recently used. */
    fun get(hash: String): ByteArray? {
        if (!valid(hash)) return null
        val f = fileOf(hash)
        return synchronized(lock) {
            try {
                Files.readAllBytes(f).also { Files.setLastModifiedTime(f, java.nio.file.attribute.FileTime.fromMillis(stamp())) }
            } catch (_: IOException) {
                null
            }
        }
    }

    /** Stores our own image. Returns its hash, or null when it is empty or larger than [maxItemBytes]. */
    fun put(bytes: ByteArray): String? {
        if (bytes.isEmpty() || bytes.size > maxItemBytes) return null
        val hash = hashOf(bytes)
        store(hash, bytes)
        return hash
    }

    /** Stores bytes a peer sent for [hash] — only if they really hash to it. */
    fun putVerified(hash: String, bytes: ByteArray): Boolean {
        if (!valid(hash) || bytes.size !in 1..maxItemBytes || hashOf(bytes) != hash) return false
        store(hash, bytes)
        return true
    }

    /** Total bytes on disk right now. */
    fun sizeBytes(): Long = synchronized(lock) { entries().sumOf { it.second } }

    private fun store(hash: String, bytes: ByteArray) = synchronized(lock) {
        val f = fileOf(hash)
        if (Files.isRegularFile(f)) {
            Files.setLastModifiedTime(f, java.nio.file.attribute.FileTime.fromMillis(stamp()))
            return@synchronized
        }
        val tmp = dir.resolve("$hash.tmp")
        Files.write(tmp, bytes)
        Files.move(tmp, f, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        Files.setLastModifiedTime(f, java.nio.file.attribute.FileTime.fromMillis(stamp()))
        evict()
    }

    /** Oldest first until the total fits. */
    private fun evict() {
        val all = entries().sortedBy { it.third }
        var total = all.sumOf { it.second }
        for ((path, size, _) in all) {
            if (total <= maxBytes) break
            runCatching { Files.deleteIfExists(path) }
            total -= size
        }
    }

    private fun entries(): List<Triple<Path, Long, Long>> = Files.list(dir).use { s ->
        s.filter { it.fileName.toString().endsWith(SUFFIX) }
            .map { Triple(it, runCatching { Files.size(it) }.getOrDefault(0L), runCatching { Files.getLastModifiedTime(it).toMillis() }.getOrDefault(0L)) }
            .collect(java.util.stream.Collectors.toList())
    }

    // A strictly increasing stamp: file mtimes have coarse resolution on some filesystems, and LRU order must not tie.
    private var lastStamp = 0L
    private fun stamp(): Long = synchronized(lock) {
        val now = dev.connect.core.time.WallClock.nowMs()
        lastStamp = if (now > lastStamp) now else lastStamp + 1
        lastStamp
    }

    private fun fileOf(hash: String): Path = dir.resolve(hash + SUFFIX)

    companion object {
        const val DEFAULT_MAX_BYTES = 16L * 1024 * 1024
        const val DEFAULT_MAX_ITEM_BYTES = 64 * 1024
        private const val SUFFIX = ".img"
        private const val HASH_HEX_LENGTH = 64
        private val HEX = Regex("^[0-9a-f]{$HASH_HEX_LENGTH}$")

        fun valid(hash: String): Boolean = HEX.matches(hash)

        fun hashOf(bytes: ByteArray): String =
            MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    }
}
