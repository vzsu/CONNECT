package dev.connect.plugins.files

import kotlinx.serialization.Serializable

/** file-transfer.md "Data structures". Hashes are raw 32-byte BLAKE3 digests (concatenated), not hex strings. */
@Serializable
class FileOffer(
    /** ULID — stable across reconnects, this is the resume key. */
    val transferId: String,
    /** Basename only, and still attacker-controlled: always run through [Names.sanitize]. */
    val name: String,
    val size: Long,
    val mime: String? = null,
    val rootHash: ByteArray,
    /** BLAKE3 per chunk, 32 bytes each, in order. */
    val chunkHashes: ByteArray,
    /** Byte offset of each chunk start. */
    val chunkBoundaries: LongArray,
    val modifiedAt: Long,
) {
    val chunks: Int get() = chunkBoundaries.size
    fun chunkLength(i: Int): Int = ((if (i + 1 < chunkBoundaries.size) chunkBoundaries[i + 1] else size) - chunkBoundaries[i]).toInt()
    fun chunkHash(i: Int): ByteArray = chunkHashes.copyOfRange(i * 32, i * 32 + 32)
    fun valid(): Boolean = size >= 0 && rootHash.size == 32 && chunkHashes.size == chunks * 32 && chunks >= 1 &&
        chunkBoundaries[0] == 0L && (1 until chunks).all { chunkBoundaries[it] > chunkBoundaries[it - 1] } &&
        chunkBoundaries.last() <= size && (0 until chunks).all { chunkLength(it) in 0..FastCdc.MAX }
}

/** One wire piece of a chunk. A chunk (≤ 4 MB) is sent as ≤ 256 KB pieces so no side ever buffers a whole chunk. */
@Serializable
class ChunkHeader(val transferId: String, val index: Int, val offset: Long, val length: Int)

@Serializable class Accept(val transferId: String, val destHint: String? = null)
@Serializable class Reject(val transferId: String, val reason: String)
/** The resume message: the receiver — the only party that knows what hit the disk — says what it holds. */
@Serializable class Have(val transferId: String, val bitmap: ByteArray)
/**
 * [sent]: chunk bytes sent this round. `file.done` rides CONTROL and the chunks ride BULK — separate streams, so DONE
 * can arrive first; the receiver verifies once it has processed [sent] bytes. -1 from a peer that doesn't say.
 */
@Serializable class Done(val transferId: String, val rootHash: ByteArray, val sent: Long = -1)
@Serializable class Verify(val transferId: String, val ok: Boolean, val missing: IntArray = IntArray(0), val reason: String? = null)
/** [failed]: the receiver hit an error (disk full, folder gone) — the sender shows FAILED with [reason], not CANCELLED. */
@Serializable class Cancel(val transferId: String, val reason: String = "cancelled", val failed: Boolean = false)
@Serializable class Pause(val transferId: String)

enum class TransferState { QUEUED, OFFERED, ACTIVE, PAUSED, WAITING, COMPLETE, FAILED, CANCELLED, REJECTED;
    val terminal: Boolean get() = this == COMPLETE || this == FAILED || this == CANCELLED || this == REJECTED
}

enum class Direction { OUT, IN }

@Serializable
data class TransferView(
    val transferId: String,
    val direction: Direction,
    val peer: String,
    val name: String,
    val size: Long,
    val bytes: Long,
    val state: TransferState,
    val rateBps: Long = 0,
    val error: String? = null,
    val location: String? = null,
    val createdAt: Long = 0,
)
