package dev.connect.core.envelope

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.cbor.Cbor
import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream

/**
 * CBOR codec — ✅ DECIDED in message-envelope.md. Never JSON on the wire, never base64 payloads.
 * Unknown fields are ignored (versioning rule 2).
 */
@OptIn(ExperimentalSerializationApi::class)
object Wire {
    val cbor: Cbor = Cbor {
        ignoreUnknownKeys = true
        preferCborLabelsOverNames = true
        encodeDefaults = false
        // Every ByteArray (payloads, keys, hashes) is a CBOR byte string — never an array of small integers, which
        // would nearly double bulk traffic.
        alwaysUseByteString = true
    }

    fun encode(env: Envelope): ByteArray = cbor.encodeToByteArray(Envelope.serializer(), env)
    fun decode(bytes: ByteArray): Envelope = cbor.decodeFromByteArray(Envelope.serializer(), bytes)

    fun <T> encodeBody(serializer: KSerializer<T>, value: T): ByteArray = cbor.encodeToByteArray(serializer, value)
    fun <T> decodeBody(serializer: KSerializer<T>, bytes: ByteArray): T = cbor.decodeFromByteArray(serializer, bytes)

    inline fun <reified T> body(value: T): ByteArray =
        cbor.encodeToByteArray(kotlinx.serialization.serializer<T>(), value)
    inline fun <reified T> read(bytes: ByteArray): T =
        cbor.decodeFromByteArray(kotlinx.serialization.serializer<T>(), bytes)
}

/**
 * Wire framing on reliable streams: 4-byte big-endian length prefix, then the frame.
 * On datagrams, the datagram boundary is the frame.
 */
object Framing {
    /** Hard upper bound on one frame; CONTROL messages over 64 KB should have been BULK. */
    const val MAX_FRAME = 8 * 1024 * 1024

    fun write(out: OutputStream, frame: ByteArray) {
        val n = frame.size
        out.write(byteArrayOf((n ushr 24).toByte(), (n ushr 16).toByte(), (n ushr 8).toByte(), n.toByte()))
        out.write(frame)
    }

    fun prefix(frame: ByteArray): ByteArray {
        val n = frame.size
        val out = ByteArray(4 + n)
        out[0] = (n ushr 24).toByte(); out[1] = (n ushr 16).toByte(); out[2] = (n ushr 8).toByte(); out[3] = n.toByte()
        System.arraycopy(frame, 0, out, 4, n)
        return out
    }

    /** Blocking read of one frame. Returns null on clean EOF at a frame boundary. */
    fun read(input: InputStream): ByteArray? {
        val hdr = ByteArray(4)
        var got = 0
        while (got < 4) {
            val r = input.read(hdr, got, 4 - got)
            if (r < 0) { if (got == 0) return null else throw EOFException("truncated frame header") }
            got += r
        }
        val n = ((hdr[0].toInt() and 0xff) shl 24) or ((hdr[1].toInt() and 0xff) shl 16) or
            ((hdr[2].toInt() and 0xff) shl 8) or (hdr[3].toInt() and 0xff)
        require(n in 0..MAX_FRAME) { "frame length $n out of range" }
        val buf = ByteArray(n)
        var off = 0
        while (off < n) {
            val r = input.read(buf, off, n - off)
            if (r < 0) throw EOFException("truncated frame body")
            off += r
        }
        return buf
    }
}

/**
 * Incremental decoder for length-prefixed frames delivered in arbitrary chunk sizes.
 * Push bytes in, pull complete frames out.
 */
class FrameDecoder(private val maxFrame: Int = Framing.MAX_FRAME) {
    private var buf = ByteArray(4096)
    private var len = 0

    fun push(data: ByteArray, off: Int = 0, n: Int = data.size) {
        if (len + n > buf.size) buf = buf.copyOf(maxOf(buf.size * 2, len + n))
        System.arraycopy(data, off, buf, len, n)
        len += n
    }

    fun next(): ByteArray? {
        if (len < 4) return null
        val n = ((buf[0].toInt() and 0xff) shl 24) or ((buf[1].toInt() and 0xff) shl 16) or
            ((buf[2].toInt() and 0xff) shl 8) or (buf[3].toInt() and 0xff)
        require(n in 0..maxFrame) { "frame length $n out of range" }
        if (len < 4 + n) return null
        val frame = buf.copyOfRange(4, 4 + n)
        System.arraycopy(buf, 4 + n, buf, 0, len - 4 - n)
        len -= 4 + n
        return frame
    }
}
