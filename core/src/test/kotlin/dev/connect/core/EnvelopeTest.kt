package dev.connect.core

import dev.connect.core.envelope.Envelope
import dev.connect.core.envelope.FrameDecoder
import dev.connect.core.envelope.Framing
import dev.connect.core.envelope.RealtimeFilter
import dev.connect.core.envelope.StreamClass
import dev.connect.core.envelope.Ulid
import dev.connect.core.envelope.Wire
import kotlinx.serialization.Serializable
import kotlinx.serialization.cbor.CborLabel
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class EnvelopeTest {
    private fun env(i: Int, cls: StreamClass = StreamClass.CONTROL, payload: ByteArray = ByteArray(i % 300) { it.toByte() }) =
        Envelope(id = Ulid.next(), from = "aaaaaaaaaaaaaaaa", to = "bbbbbbbbbbbbbbbb", type = "input.motion", cap = "input.inject",
            cls = cls, seq = i.toLong(), ts = 1_700_000_000_000_000L + i, corr = if (i % 2 == 0) "c$i" else null, payload = payload)

    @Test fun `round trip keeps every field`() {
        val e = env(7, StreamClass.REALTIME)
        val d = Wire.decode(Wire.encode(e))
        assertEquals(e.id, d.id); assertEquals(e.from, d.from); assertEquals(e.to, d.to); assertEquals(e.type, d.type)
        assertEquals(e.cap, d.cap); assertEquals(e.cls, d.cls); assertEquals(e.seq, d.seq); assertEquals(e.ts, d.ts)
        assertEquals(e.corr, d.corr); assertContentEquals(e.payload, d.payload); assertEquals(Envelope.PROTOCOL_VERSION, d.v)
    }

    /** Versioning rule 2: a newer peer's extra field is ignored, not an error. */
    @Serializable
    class FutureEnvelope(
        @CborLabel(0) val v: Int, @CborLabel(1) val id: String, @CborLabel(2) val from: String, @CborLabel(4) val type: String,
        @CborLabel(5) val cap: String, @CborLabel(6) val cls: Int, @CborLabel(10) val payload: ByteArray,
        @CborLabel(42) val somethingNew: String,
    )

    @Test fun `unknown fields from a newer peer are ignored`() {
        val bytes = Wire.encodeBody(FutureEnvelope.serializer(),
            FutureEnvelope(2, "id1", "x", "clip.offer", "clip.write", 1, byteArrayOf(9), "from the future"))
        val d = Wire.decode(bytes)
        assertEquals("clip.offer", d.type); assertEquals(StreamClass.CONTROL, d.cls); assertContentEquals(byteArrayOf(9), d.payload)
    }

    @Test fun `1000 framed envelopes survive arbitrary chunking`() {
        val envs = (0 until 1000).map { env(it) }
        val stream = java.io.ByteArrayOutputStream().also { o -> envs.forEach { Framing.write(o, Wire.encode(it)) } }.toByteArray()
        val dec = FrameDecoder()
        val out = mutableListOf<Envelope>()
        val r = Random(1)
        var off = 0
        while (off < stream.size) {
            val n = minOf(stream.size - off, r.nextInt(1, 700))
            dec.push(stream, off, n); off += n
            while (true) out += Wire.decode(dec.next() ?: break)
        }
        assertEquals(envs.map { it.id }, out.map { it.id })
        // Blocking reader agrees with the push decoder.
        val input = stream.inputStream()
        repeat(1000) { assertEquals(envs[it].id, Wire.decode(Framing.read(input)!!).id) }
        assertEquals(null, Framing.read(input))
    }

    @Test fun `payload bytes are carried as a CBOR byte string`() {
        val payload = ByteArray(64 * 1024) { (it * 7).toByte() }
        val size = Wire.encode(env(1, StreamClass.BULK, payload)).size
        assertTrue(size < payload.size + 200, "64 KB payload encoded to $size B")
    }

    @Test fun `envelope overhead stays small`() {
        val e = env(1, StreamClass.REALTIME, ByteArray(0)).copy(corr = null)
        val size = Wire.encode(e).size
        println("envelope overhead (empty payload, realtime): $size bytes")
        assertTrue(size < 120, "overhead $size B (spec target < 120 B)")
    }

    @Test fun `realtime filter drops duplicates, reordering and stale input`() {
        val f = RealtimeFilter()
        fun e(seq: Long) = env(0, StreamClass.REALTIME).let {
            Envelope(id = it.id, from = "p", type = "input.motion", cap = "input.inject", cls = StreamClass.REALTIME, seq = seq)
        }
        assertEquals(RealtimeFilter.Verdict.ACCEPT, f.check(e(1), null, 0))
        assertEquals(RealtimeFilter.Verdict.DROP_DUPLICATE, f.check(e(1), null, 0))
        assertEquals(RealtimeFilter.Verdict.ACCEPT, f.check(e(5), null, 0))
        assertEquals(RealtimeFilter.Verdict.DROP_OUT_OF_ORDER, f.check(e(3), null, 0))
        // 80 ms old with a synced clock: older than the 50 ms budget, so it would make the cursor jump backwards.
        assertEquals(RealtimeFilter.Verdict.DROP_STALE, f.check(e(6), 1_000_000, 1_080_000))
        assertEquals(RealtimeFilter.Verdict.ACCEPT, f.check(e(7), 1_000_000, 1_010_000))
        f.resetPeer("p") // a new session restarts sequence numbers
        assertEquals(RealtimeFilter.Verdict.ACCEPT, f.check(e(0), null, 0))
    }
}
