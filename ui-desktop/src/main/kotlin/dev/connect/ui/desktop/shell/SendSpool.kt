package dev.connect.ui.desktop.shell

import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.util.UUID

/**
 * Explorer starts one process per selected file. Each drops its file into a spool; the first to take the lock waits a
 * moment, collects everything spooled for the same target, and is the only one that sends (or shows the picker). The
 * rest exit at once — one picker for a 20-file selection, not 20.
 */
class SendSpool(private val dir: Path, private val target: String) {
    private var lock: FileLock? = null

    fun add(file: String) {
        Files.createDirectories(dir)
        Files.writeString(dir.resolve("${UUID.randomUUID()}.$target"), file)
    }

    /** True if this process leads: it keeps the lock until it exits. */
    fun lead(): Boolean {
        val ch = FileChannel.open(dir.resolve("$target.lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE)
        lock = runCatching { ch.tryLock() }.getOrNull()
        if (lock == null) ch.close()
        return lock != null
    }

    /** Waits [settleMillis] for siblings still starting, then takes every spooled path for this target. */
    fun drain(settleMillis: Long): List<String> {
        Thread.sleep(settleMillis)
        val mine = Files.list(dir).use { s -> s.filter { it.fileName.toString().endsWith(".$target") }.toList() }
        return mine.mapNotNull { p -> runCatching { Files.readString(p).also { Files.delete(p) } }.getOrNull() }.distinct()
    }
}
