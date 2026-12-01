import dev.carpathian.sdr.core.decoders.rds.*
import kotlin.math.*
import kotlin.test.*

/** Review-only checks. Synthetic waveform is NOT an independent RDS/MPX oracle. */
class RdsMpxReviewTest {
    private fun waveform(count: Int = 400, ppm: Double = 0.0): Pair<IntArray, FloatArray> {
        val bits = IntArray(count) { i -> ((i * 73 + i / 7 + 19) % 11) % 2 }
        val polarity = IntArray(count)
        var sign = 1
        for (i in bits.indices) {
            if (bits[i] == 1) sign = -sign
            polarity[i] = sign
        }
        val samples =
            FloatArray(floor(count * 144 / (1 + ppm / 1e6)).toInt()) { i ->
                val pos = i * (1 + ppm / 1e6) / 144
                val b = floor(pos).toInt().coerceAtMost(count - 1)
                val s = if (pos - b < .5) polarity[b] else -polarity[b]
                (.3 * s * cos(2 * PI * 57000 * i / 171000)).toFloat()
            }
        return bits to samples
    }

    @Test
    fun suppliedSmokeRunsAgainstReviewed0241ProtocolClasses() {
        val (bits, samples) = waveform()
        val recovered = mutableListOf<Int>()
        val frontend = RdsMpxFrontend { bit, _ -> recovered.add(bit) }
        frontend.accept(samples, firstSample = 0)
        frontend.finish()
        val best =
            (0..3).minOf { offset ->
                (0 until minOf(recovered.size, bits.size - offset)).count {
                    recovered[it] != bits[it + offset]
                }
            }
        assertTrue(recovered.size > 350)
        assertTrue(best < 5, "Synthetic bitstream failed with $best errors")
    }

    @Test
    fun chunkSizesPreserveBitsAndSourceSampleTimestamps() {
        val samples = waveform().second
        fun run(chunk: Int): List<Pair<Int, Long>> {
            val out = mutableListOf<Pair<Int, Long>>()
            val f = RdsMpxFrontend { bit, tick -> out.add(bit to tick) }
            var p = 0
            while (p < samples.size) {
                val n = minOf(chunk, samples.size - p)
                f.accept(samples.copyOfRange(p, p + n), firstSample = 80000L + p)
                p += n
            }
            assertTrue(out.size > 300)
            assertTrue(out.all { it.second in 80000L until 80000L + samples.size })
            return out
        }
        assertEquals(run(137), run(2048))
    }

    @Test
    fun updatedProtocolEofRemainsIdempotentAndRejectsMoreInput() {
        val events = mutableListOf<RdsEvent>()
        val d = RdsMpxDecoder { e, _ -> events.add(e) }
        d.start(MpxOrigin("source", "one", 80000, 171000))
        d.accept(waveform().second, 80000)
        d.endOfInput()
        val size = events.size
        d.endOfInput()
        assertEquals(size, events.size)
        val eof = events.filterIsInstance<RdsEvent.Status>().last()
        assertEquals("eof", eof.reason)
        assertFalse(eof.locked)
        assertFailsWith<IllegalStateException> { d.accept(floatArrayOf(0f), 137600) }
        d.close()
    }

    @Test
    fun rejectedFirstBlockMustNotBindSourceClock() {
        val f = RdsMpxFrontend { _, _ -> }
        assertFailsWith<IllegalArgumentException> {
            f.accept(floatArrayOf(0f, Float.NaN), firstSample = 0)
        }
        // Entire rejected block must leave clock/state untouched, as its contract says.
        f.accept(waveform().second, firstSample = 80000)
    }

    @Test
    fun newSourceStartMustNotCarryPreviousSourceTimestamp() {
        val events = mutableListOf<Pair<RdsEvent, Long?>>()
        val d = RdsMpxDecoder { e, tick -> events.add(e to tick) }
        d.start(MpxOrigin("first", "one", 80000, 171000))
        d.accept(waveform().second, 80000)
        d.start(MpxOrigin("second", "two", 100, 171000))
        val (status, tick) = events.last()
        assertEquals("second", (status as RdsEvent.Status).provenance.sourceId)
        assertNull(
            tick,
            "New source status must not inherit the last recovered sample from the old source",
        )
        d.close()
    }

    @Test
    fun unmarkedMissingInitialSamplesMustBeRejected() {
        val d = RdsMpxDecoder { _, _ -> }
        d.start(MpxOrigin("source", "one", 9000, 171000))
        assertFailsWith<IllegalArgumentException> { d.accept(floatArrayOf(0f), 10000) }
        d.close()
    }

    @Test
    fun sustainedSymbolClockOffsetRequiresTimingRecovery() {
        val (bits, samples) = waveform(16000, 200.0)
        val out = mutableListOf<Int>()
        val f = RdsMpxFrontend { b, _ -> out.add(b) }
        var p = 0
        while (p < samples.size) {
            val n = minOf(317, samples.size - p)
            f.accept(samples.copyOfRange(p, p + n), firstSample = p.toLong())
            p += n
        }
        val best =
            (0..4).minOf { offset ->
                (0 until minOf(out.size, bits.size - offset))
                    .count { out[it] != bits[it + offset] }
                    .toDouble() / minOf(out.size, bits.size - offset)
            }
        println(
            "Synthetic symbol-clock +200ppm: recovered=${out.size}; best fixed-alignment BER=$best"
        )
        assertTrue(
            best < .01,
            "Fixed symbol timing drifted: BER=$best; this is a synthetic clock-offset check, not an RF benchmark",
        )
    }
}
