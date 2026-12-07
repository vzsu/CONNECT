package dev.connect.plugins.files

import dev.connect.core.session.crypto.Blake3Stream
import java.io.InputStream

/**
 * FastCDC content-defined chunking (Xia et al., USENIX ATC 2016) with normalised chunking — file-transfer.md
 * "Chunking": target 1 MB, min 256 KB, max 4 MB, BLAKE3 per chunk and over the whole file.
 *
 * Streaming: the file is read in 256 KB blocks and never held in memory, whatever its size.
 */
object FastCdc {
    const val MIN = 256 * 1024
    const val AVG = 1024 * 1024
    const val MAX = 4 * 1024 * 1024
    private const val READ = 256 * 1024

    // Normalised chunking: a harder mask before the average size, an easier one after (NC level 2).
    private val MASK_S = ((1L shl 22) - 1) shl (64 - 22)
    private val MASK_L = ((1L shl 18) - 1) shl (64 - 18)

    /** Deterministic gear table: boundaries must agree between every build on every device. */
    private val GEAR = LongArray(256).also {
        var x = 0x2545F4914F6CDD1DL
        for (i in 0 until 256) { x = x xor (x shl 13); x = x xor (x ushr 7); x = x xor (x shl 17); it[i] = x }
    }

    class Index(val size: Long, val boundaries: LongArray, val hashes: ByteArray, val rootHash: ByteArray) {
        val chunks: Int get() = boundaries.size
        fun chunkLength(i: Int): Int = ((if (i + 1 < boundaries.size) boundaries[i + 1] else size) - boundaries[i]).toInt()
        fun hash(i: Int): ByteArray = hashes.copyOfRange(i * 32, i * 32 + 32)
    }

    fun index(input: InputStream): Index {
        val buf = ByteArray(READ)
        val bounds = ArrayList<Long>()
        val hashes = java.io.ByteArrayOutputStream()
        val whole = Blake3Stream()
        var chunkHash = Blake3Stream()
        var chunkStart = 0L
        var chunkLen = 0
        var gear = 0L
        var pos = 0L
        bounds += 0L
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            if (n == 0) continue
            whole.update(buf, 0, n)
            var i = 0
            var segStart = 0
            while (i < n) {
                if (chunkLen < MIN) { // FastCDC skips hashing below the minimum size
                    val skip = minOf(MIN - chunkLen, n - i)
                    i += skip; chunkLen += skip
                    continue
                }
                gear = (gear shl 1) + GEAR[buf[i].toInt() and 0xff]
                i++; chunkLen++
                val mask = if (chunkLen < AVG) MASK_S else MASK_L
                if ((gear and mask) == 0L || chunkLen >= MAX) {
                    chunkHash.update(buf, segStart, i - segStart); segStart = i
                    hashes.write(chunkHash.digest())
                    chunkStart += chunkLen
                    bounds += chunkStart
                    chunkHash = Blake3Stream(); chunkLen = 0; gear = 0
                }
            }
            if (segStart < n) chunkHash.update(buf, segStart, n - segStart)
            pos += n
        }
        if (chunkLen > 0 || pos == 0L) hashes.write(chunkHash.digest()) else bounds.removeAt(bounds.size - 1)
        return Index(pos, bounds.toLongArray(), hashes.toByteArray(), whole.digest())
    }
}
