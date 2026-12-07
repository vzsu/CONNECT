package dev.connect.platform.android.storage

import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import androidx.core.content.edit
import androidx.core.net.toUri
import androidx.documentfile.provider.DocumentFile
import dev.connect.plugins.files.Destination
import dev.connect.plugins.files.DirectoryDestination
import dev.connect.plugins.files.FileSource
import dev.connect.plugins.files.Names
import dev.connect.plugins.files.PartFile
import dev.connect.plugins.files.PathSources
import dev.connect.plugins.files.RandomReader
import dev.connect.plugins.files.SourceResolver
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream

/** The chosen folder can no longer be written: the UI turns this into "choose the folder again". */
class DestinationUnavailable(message: String, cause: Throwable? = null) : IOException(message, cause)

/**
 * What a SAF tree supports, detected once **when the user picks it** (kotlin-setup-and-storage.md), never discovered
 * at the end of a 10 GB transfer. [randomAccess]: `openFileDescriptor("rw")` with positioned writes — needed to write
 * the `.part` in place and resume. [rename]: `DocumentsContract.renameDocument` — otherwise finalising copies.
 */
data class TreeCapabilities(val randomAccess: Boolean, val rename: Boolean) {
    /** Shown at selection time when the folder forces the slow path. */
    val warning: String? get() = when {
        !randomAccess ->
            "This folder can't be written in place, so files are received into app storage first and copied in when complete " +
                "(needs twice the space)."
        !rename -> "This folder doesn't support renaming, so each finished file is copied once more."
        else -> null
    }
}

/**
 * Where received files land, chosen by the user (SAF tree, persisted) — and where they land before anything is
 * chosen: the app's own Downloads directory, so nothing is lost while the user hasn't picked a folder yet.
 */
class DestinationStore(private val context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("connect.storage", Context.MODE_PRIVATE)
    private val _needsRepick = MutableStateFlow(prefs.getBoolean(KEY_REPICK, false))
    /** True once a write found the persisted folder revoked/deleted; cleared by [select]. */
    val needsRepick: StateFlow<Boolean> = _needsRepick

    // The service and the activity each hold a store; a revocation the service records must reach the activity's
    // banner live. SharedPreferences keeps listeners weakly, hence the field.
    private val listener = SharedPreferences.OnSharedPreferenceChangeListener { p, key ->
        if (key == KEY_REPICK || key == null) _needsRepick.value = p.getBoolean(KEY_REPICK, false)
    }
    init { prefs.registerOnSharedPreferenceChangeListener(listener) }

    val tree: Uri? get() = prefs.getString(KEY_TREE, null)?.let(Uri::parse)
    val capabilities: TreeCapabilities get() = TreeCapabilities(prefs.getBoolean(KEY_RW, true), prefs.getBoolean(KEY_RENAME, true))

    /** Fallback before a folder is chosen, and the staging area for trees without random access. */
    val appDir: File get() = File(context.getExternalFilesDir(android.os.Environment.DIRECTORY_DOWNLOADS) ?: context.filesDir, "CONNECT")
    val stagingDir: File get() = File(context.filesDir, "incoming")

    /** The user picked [uri] with ACTION_OPEN_DOCUMENT_TREE: persist the grant, probe it, remember both. */
    fun select(uri: Uri): TreeCapabilities {
        val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        context.contentResolver.takePersistableUriPermission(uri, flags)
        tree?.takeIf { it != uri }?.let { old -> runCatching { context.contentResolver.releasePersistableUriPermission(old, flags) } }
        val caps = probe(context.contentResolver, uri)
        prefs.edit {
            putString(KEY_TREE, uri.toString()).putBoolean(KEY_RW, caps.randomAccess).putBoolean(KEY_RENAME, caps.rename)
                .putBoolean(KEY_REPICK, false)
        }
        _needsRepick.value = false
        return caps
    }

    fun clear() { prefs.edit { remove(KEY_TREE).putBoolean(KEY_REPICK, false) }; _needsRepick.value = false }

    internal fun markRevoked() { prefs.edit { putBoolean(KEY_REPICK, true) }; _needsRepick.value = true }

    fun description(): String = tree?.let { DocumentFile.fromTreeUri(context, it)?.name ?: it.toString() } ?: appDir.path

    private fun probe(cr: ContentResolver, tree: Uri): TreeCapabilities {
        val dir = DocumentFile.fromTreeUri(context, tree) ?: return TreeCapabilities(randomAccess = false, rename = false)
        val doc = dir.createFile(OCTET, ".connect-probe-${System.nanoTime()}") ?: return TreeCapabilities(randomAccess = false, rename = false)
        var uri = doc.uri
        val rw = runCatching {
            cr.openFileDescriptor(uri, "rw")!!.use { pfd ->
                val one = byteArrayOf(42)
                Os.pwrite(pfd.fileDescriptor, one, 0, 1, PROBE_OFFSET) == 1 &&
                    ByteArray(1).let { Os.pread(pfd.fileDescriptor, it, 0, 1, PROBE_OFFSET) == 1 && it[0] == one[0] }
            }
        }.getOrDefault(false)
        val renamed = runCatching { DocumentsContract.renameDocument(cr, uri, ".connect-probe-renamed-${System.nanoTime()}") }.getOrNull()
        if (renamed != null) uri = renamed
        runCatching { DocumentsContract.deleteDocument(cr, uri) }
        return TreeCapabilities(randomAccess = rw, rename = renamed != null)
    }

    companion object {
        const val OCTET = "application/octet-stream"
        private const val KEY_TREE = "tree"
        private const val KEY_RW = "rw"
        private const val KEY_RENAME = "rename"
        private const val KEY_REPICK = "repick"
        private const val PROBE_OFFSET = 4096L
    }
}

/**
 * The files plugin's [Destination] on Android. Re-reads [DestinationStore] on every new transfer, so choosing a
 * folder takes effect without restarting the daemon. Refs are content URIs (SAF) or absolute paths (app storage /
 * staging); each call is routed by the ref's shape.
 */
class AndroidDestination(private val context: Context, private val store: DestinationStore) : Destination {
    private val cr = context.contentResolver
    private fun local(dir: File) = DirectoryDestination(dir.toPath())

    override val description: String get() = store.description()

    override fun createPart(name: String, size: Long): PartFile {
        val tree = store.tree ?: return local(store.appDir).createPart(name, size)
        val caps = store.capabilities
        if (!caps.randomAccess) return local(store.stagingDir).createPart(name, size) // copied into the tree on finalize
        return guarded {
            val dir = treeDir(tree)
            val partName = Names.candidates(Names.sanitize(name) + ".part").first { dir.findFile(it) == null }
            val doc = dir.createFile(DestinationStore.OCTET, partName) ?: throw DestinationUnavailable("Couldn't create a file in ${store.description()}")
            SafPart(cr, doc.uri)
        }
    }

    override fun reopenPart(ref: String): PartFile? =
        if (isUri(ref)) guarded { if (DocumentFile.fromSingleUri(context, ref.toUri())?.exists() == true) SafPart(cr, ref.toUri()) else null }
        else localFor(ref).reopenPart(ref)

    override fun deletePart(ref: String) {
        if (isUri(ref)) runCatching { DocumentsContract.deleteDocument(cr, ref.toUri()) } else localFor(ref).deletePart(ref)
    }

    override fun finalize(part: PartFile, name: String): String {
        val tree = store.tree
        val safe = Names.sanitize(name)
        if (!isUri(part.ref)) {
            // App storage (no folder chosen) finalises by a move; only a part staged for a no-"rw" tree is copied in.
            if (tree == null || !part.ref.startsWith(store.stagingDir.path)) return local(store.appDir).finalize(part, name)
            part.force(); part.close()
            return guarded {
                val dir = treeDir(tree)
                val target = dir.createFile(DestinationStore.OCTET, unique(dir, safe)) ?: throw DestinationUnavailable("Couldn't create $safe")
                File(part.ref).inputStream().use { input -> cr.openOutputStream(target.uri, "w")!!.use { input.copyTo(it, COPY_BUF) } }
                File(part.ref).delete()
                target.uri.toString()
            }
        }
        part.force(); part.close()
        return guarded {
            val dir = tree?.let(::treeDir) ?: throw DestinationUnavailable("No destination folder set")
            val finalName = unique(dir, safe)
            val src = part.ref.toUri()
            val renamed = if (store.capabilities.rename) runCatching { DocumentsContract.renameDocument(cr, src, finalName) }.getOrNull() else null
            if (renamed != null) return@guarded renamed.toString()
            // Rename unsupported (or failed for this provider): copy, then drop the part.
            val target = dir.createFile(DestinationStore.OCTET, finalName) ?: throw DestinationUnavailable("Couldn't create $finalName")
            cr.openInputStream(src)!!.use { input -> cr.openOutputStream(target.uri, "w")!!.use { input.copyTo(it, COPY_BUF) } }
            runCatching { DocumentsContract.deleteDocument(cr, src) }
            target.uri.toString()
        }
    }

    override fun exists(ref: String, size: Long): Boolean =
        if (isUri(ref)) {
            runCatching { DocumentFile.fromSingleUri(context, ref.toUri())?.let { it.exists() && it.length() == size } ?: false }.getOrDefault(false)
        } else {
            localFor(ref).exists(ref, size)
        }

    override fun usableSpace(): Long? = if (store.tree == null) local(store.appDir).usableSpace() else null

    private fun isUri(ref: String) = ref.startsWith("content://")
    private fun localFor(ref: String) = local(if (ref.startsWith(store.stagingDir.path)) store.stagingDir else store.appDir)

    private fun treeDir(tree: Uri): DocumentFile {
        val dir = DocumentFile.fromTreeUri(context, tree) ?: throw DestinationUnavailable("No destination folder set")
        if (!dir.exists() || !dir.canWrite()) throw DestinationUnavailable("${store.description()} is no longer writable — choose the folder again")
        return dir
    }

    private fun unique(dir: DocumentFile, name: String) = Names.candidates(name).first { dir.findFile(it) == null }

    /** Every SAF write: a revoked grant, a deleted folder or a removed SD card becomes a re-pick prompt, not a crash. */
    private inline fun <T> guarded(block: () -> T): T = try {
        block()
    } catch (e: DestinationUnavailable) {
        store.markRevoked(); throw e
    } catch (e: SecurityException) {
        store.markRevoked(); throw DestinationUnavailable("Lost access to ${store.description()} — choose the folder again", e)
    } catch (e: FileNotFoundException) {
        store.markRevoked(); throw DestinationUnavailable("${store.description()} is gone — choose the folder again", e)
    } catch (e: IllegalArgumentException) {
        store.markRevoked(); throw DestinationUnavailable("${store.description()} is not usable — choose the folder again", e)
    }

    private companion object { const val COPY_BUF = 1 shl 20 }
}

/** A `.part` document opened `"rw"`: positioned reads and writes straight on the descriptor (pread/pwrite). */
class SafPart(cr: ContentResolver, private val uri: Uri) : PartFile {
    private val pfd: ParcelFileDescriptor = cr.openFileDescriptor(uri, "rw") ?: throw DestinationUnavailable("Couldn't open $uri for writing")
    override val ref: String = uri.toString()

    override fun write(offset: Long, data: ByteArray, off: Int, len: Int) {
        var done = 0
        while (done < len) done += Os.pwrite(pfd.fileDescriptor, data, off + done, len - done, offset + done)
    }

    override fun read(offset: Long, buf: ByteArray, off: Int, len: Int): Int {
        val n = Os.pread(pfd.fileDescriptor, buf, off, len, offset)
        return if (n == 0 && len > 0) -1 else n
    }

    override fun force() {
        try { Os.fsync(pfd.fileDescriptor) } catch (e: ErrnoException) {
            // Some providers hand out descriptors that cannot be synced; the data is still written.
            if (e.errno != OsConstants.EINVAL && e.errno != OsConstants.EROFS) throw IOException("fsync failed", e)
        }
    }

    override fun close() = pfd.close()
}

/**
 * Files to send: content URIs from the picker or the share sheet (the grant is held by the service, see
 * ConnectService), or plain paths. Random access uses pread on the descriptor; providers that hand out pipes fall
 * back to a sequential stream that reopens when asked to seek backwards.
 */
class AndroidSources(private val context: Context) : SourceResolver {
    override fun resolve(ref: String): FileSource? {
        if (!ref.startsWith("content://")) return PathSources.resolve(ref.removePrefix("file://"))
        val cr = context.contentResolver
        val uri = ref.toUri()
        var name: String? = null
        var size = -1L
        var modified = 0L
        runCatching {
            cr.query(uri, null, null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    c.getColumnIndex(OpenableColumns.DISPLAY_NAME).takeIf { it >= 0 }?.let { name = c.getString(it) }
                    c.getColumnIndex(OpenableColumns.SIZE).takeIf { it >= 0 && !c.isNull(it) }?.let { size = c.getLong(it) }
                    c.getColumnIndex(DocumentsContract.Document.COLUMN_LAST_MODIFIED).takeIf { it >= 0 && !c.isNull(it) }?.let { modified = c.getLong(it) }
                }
            }
        }.onFailure { if (it is SecurityException) return null }
        if (size < 0) size = runCatching { cr.openFileDescriptor(uri, "r")?.use { it.statSize } }.getOrNull() ?: return null
        if (size < 0) return null
        val display = name ?: uri.lastPathSegment?.substringAfterLast('/') ?: "file"
        return object : FileSource {
            override val ref = ref
            override val name = display
            override val size = size
            override val modifiedAt = modified
            override val mime: String? = runCatching { cr.getType(uri) }.getOrNull()
            override fun openStream(): InputStream = cr.openInputStream(uri) ?: throw FileNotFoundException(ref)
            override fun openRandom(): RandomReader = openRandom(cr, uri)
        }
    }

    private fun openRandom(cr: ContentResolver, uri: Uri): RandomReader {
        val pfd = cr.openFileDescriptor(uri, "r") ?: throw FileNotFoundException(uri.toString())
        val seekable = runCatching { Os.lseek(pfd.fileDescriptor, 0, OsConstants.SEEK_CUR); true }.getOrDefault(false)
        if (seekable) return object : RandomReader {
            override fun read(offset: Long, buf: ByteArray, off: Int, len: Int): Int =
                Os.pread(pfd.fileDescriptor, buf, off, len, offset).let { if (it == 0 && len > 0) -1 else it }
            override fun close() = pfd.close()
        }
        pfd.close()
        return SequentialReader { cr.openInputStream(uri) ?: throw FileNotFoundException(uri.toString()) }
    }
}

/** Random reads over a stream that can only go forward: skip ahead, or reopen to go back. JVM-testable. */
class SequentialReader(private val open: () -> InputStream) : RandomReader {
    private var stream: InputStream? = null
    private var pos = 0L

    override fun read(offset: Long, buf: ByteArray, off: Int, len: Int): Int {
        if (stream == null || offset < pos) { stream?.close(); stream = open(); pos = 0 }
        val s = stream!!
        while (pos < offset) {
            val skipped = s.skip(offset - pos)
            if (skipped <= 0) { if (s.read() < 0) return -1; pos++ } else pos += skipped
        }
        val n = s.read(buf, off, len)
        if (n > 0) pos += n
        return n
    }

    override fun close() { stream?.close(); stream = null }
}
