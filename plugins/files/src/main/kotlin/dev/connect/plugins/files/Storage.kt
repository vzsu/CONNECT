package dev.connect.plugins.files

import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes

/** Random-access writable `.part` file. On Android this is a SAF document; on desktop a plain file. */
interface PartFile : Closeable {
    /** Opaque, persistable reference (a path or a content URI). */
    val ref: String
    fun write(offset: Long, data: ByteArray, off: Int, len: Int)
    fun read(offset: Long, buf: ByteArray, off: Int, len: Int): Int
    /** fsync — called before the manifest records a chunk as held, never after. */
    fun force()
}

/** Where received files go. The desktop uses [DirectoryDestination]; Android supplies a SAF tree implementation. */
interface Destination {
    val description: String
    fun createPart(name: String, size: Long): PartFile
    fun reopenPart(ref: String): PartFile?
    fun deletePart(ref: String)
    /** Rename `.part` to the final, collision-free sanitised name. Returns the final ref. */
    fun finalize(part: PartFile, name: String): String
    fun exists(ref: String, size: Long): Boolean
    fun usableSpace(): Long?
}

/** A file to send. Desktop: a path. Android: a content URI resolved by the app. */
interface FileSource {
    val ref: String
    val name: String
    val size: Long
    val modifiedAt: Long
    val mime: String?
    fun openStream(): InputStream
    fun openRandom(): RandomReader
}

interface RandomReader : Closeable { fun read(offset: Long, buf: ByteArray, off: Int, len: Int): Int }

fun interface SourceResolver { fun resolve(ref: String): FileSource? }

object Names {
    private val WINDOWS_RESERVED = setOf("CON", "PRN", "AUX", "NUL") + (1..9).flatMap { listOf("COM$it", "LPT$it") }

    /** file-transfer.md "Security: the filename" — the peer controls this string. */
    fun sanitize(name: String): String = name
        .substringAfterLast('/').substringAfterLast('\\')
        .replace(Regex("""[\x00-\x1f<>:"|?*]"""), "_")
        .trim().trimEnd('.', ' ')
        .let { if (it.isBlank() || it == "." || it == "..") "unnamed" else it }
        .take(200)
        .let { if (it.uppercase().substringBefore('.') in WINDOWS_RESERVED) "_$it" else it }

    /** `name`, `name (1)`, `name (2)`… keeping the extension. */
    fun candidates(name: String): Sequence<String> {
        val dot = name.lastIndexOf('.').takeIf { it > 0 } ?: name.length
        val base = name.substring(0, dot); val ext = name.substring(dot)
        return sequenceOf(name) + generateSequence(1) { it + 1 }.map { "$base ($it)$ext" }
    }
}

class DirectoryDestination(private val dir: Path) : Destination {
    override val description: String get() = dir.toString()

    private fun inside(p: Path): Path {
        val root = dir.toAbsolutePath().normalize()
        val r = p.toAbsolutePath().normalize()
        if (!r.startsWith(root) || r == root) throw IOException("refusing to write outside $root: $r")
        return r
    }

    override fun createPart(name: String, size: Long): PartFile {
        Files.createDirectories(dir)
        val safe = Names.sanitize(name)
        val p = Names.candidates("$safe.part").map { inside(dir.resolve(it)) }.first { !Files.exists(it) }
        val ch = FileChannel.open(p, StandardOpenOption.CREATE_NEW, StandardOpenOption.READ, StandardOpenOption.WRITE)
        // Sparse pre-allocation: claims the length without writing zeros over 10 GB.
        if (size > 0) ch.write(ByteBuffer.wrap(ByteArray(1)), size - 1)
        return ChannelPart(p.toString(), ch)
    }

    override fun reopenPart(ref: String): PartFile? {
        val p = inside(java.nio.file.Paths.get(ref))
        if (!Files.exists(p)) return null
        return ChannelPart(ref, FileChannel.open(p, StandardOpenOption.READ, StandardOpenOption.WRITE))
    }

    override fun deletePart(ref: String) { runCatching { Files.deleteIfExists(inside(java.nio.file.Paths.get(ref))) } }

    override fun finalize(part: PartFile, name: String): String {
        part.force(); part.close()
        val safe = Names.sanitize(name)
        val target = Names.candidates(safe).map { inside(dir.resolve(it)) }.first { !Files.exists(it) }
        Files.move(java.nio.file.Paths.get(part.ref), target, StandardCopyOption.ATOMIC_MOVE)
        return target.toString()
    }

    override fun exists(ref: String, size: Long): Boolean = runCatching {
        val p = java.nio.file.Paths.get(ref); Files.isRegularFile(p) && Files.size(p) == size
    }.getOrDefault(false)

    override fun usableSpace(): Long? = runCatching { Files.createDirectories(dir); Files.getFileStore(dir).usableSpace }.getOrNull()
}

class ChannelPart(override val ref: String, private val ch: FileChannel) : PartFile {
    override fun write(offset: Long, data: ByteArray, off: Int, len: Int) {
        val bb = ByteBuffer.wrap(data, off, len)
        var pos = offset
        while (bb.hasRemaining()) pos += ch.write(bb, pos)
    }
    override fun read(offset: Long, buf: ByteArray, off: Int, len: Int): Int = ch.read(ByteBuffer.wrap(buf, off, len), offset)
    override fun force() = ch.force(false)
    override fun close() = ch.close()
}

/** Desktop sources: plain paths. */
object PathSources : SourceResolver {
    override fun resolve(ref: String): FileSource? {
        val p = runCatching { java.nio.file.Paths.get(ref).toAbsolutePath() }.getOrNull() ?: return null
        if (!Files.isRegularFile(p)) return null
        val attrs = Files.readAttributes(p, BasicFileAttributes::class.java)
        return object : FileSource {
            override val ref = p.toString()
            override val name = p.fileName.toString()
            override val size = attrs.size()
            override val modifiedAt = attrs.lastModifiedTime().toMillis()
            override val mime: String? = runCatching { Files.probeContentType(p) }.getOrNull()
            override fun openStream(): InputStream = Files.newInputStream(p)
            override fun openRandom(): RandomReader {
                val ch = FileChannel.open(p, StandardOpenOption.READ)
                return object : RandomReader {
                    override fun read(offset: Long, buf: ByteArray, off: Int, len: Int) = ch.read(ByteBuffer.wrap(buf, off, len), offset)
                    override fun close() = ch.close()
                }
            }
        }
    }
}
