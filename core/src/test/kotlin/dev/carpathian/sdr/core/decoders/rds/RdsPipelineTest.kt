package dev.carpathian.sdr.core.decoders.rds

import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.math.*
import kotlin.test.*

class RdsPipelineTest {
    private fun fixture(name: String = "mpx_256000_snr30_ppm0_offset0.wav"): FloatArray {
        val resource =
            javaClass.classLoader!!.getResourceAsStream("decoders/rds/$name")
                ?: File("core/src/test/resources/decoders/rds/$name").inputStream()
        return resource.use { stream ->
            val bytes = stream.readBytes()
            assertTrue(String(bytes, 0, 4) == "RIFF")
            assertEquals(
                256000,
                (bytes[24].toInt() and 255) or
                    ((bytes[25].toInt() and 255) shl 8) or
                    ((bytes[26].toInt() and 255) shl 16) or
                    ((bytes[27].toInt() and 255) shl 24),
            )
            FloatArray((bytes.size - 44) / 2) { i ->
                ((bytes[45 + 2 * i].toInt() shl 8) or (bytes[44 + 2 * i].toInt() and 255))
                    .toShort() / 32768f
            }
        }
    }

    private fun run(
        chunk: Int,
        name: String = "mpx_256000_snr30_ppm0_offset0.wav",
    ): List<RdsEvent> {
        val events = mutableListOf<RdsEvent>()
        val pipeline = RdsMpxPipeline(events::add)
        val data = fixture(name)
        pipeline.start("fixture", "known", 1_234_000)
        var i = 0
        while (i < data.size) {
            val size = minOf(chunk, data.size - i)
            pipeline.accept(data.copyOfRange(i, i + size), 1_234_000L + i)
            i += size
        }
        pipeline.endOfInput()
        pipeline.close()
        return events
    }

    @Test
    fun narrowbandFIRRejectsHighStereoSideband() {
        fun powerDb(hz: Double): Float {
            val frontend = RdsMpxFrontend { _, _ -> }
            val rate = 171000
            val tone = FloatArray(rate) { i -> (0.25 * cos(2 * PI * hz * i / rate)).toFloat() }
            var i = 0
            while (i < tone.size) {
                val n = minOf(2048, tone.size - i)
                frontend.accept(tone.copyOfRange(i, i + n), firstSample = i.toLong())
                i += n
            }
            return frontend.narrowbandLevelDb ?: fail("No filtered baseband level")
        }
        val rds = powerDb(57000.0)
        val upperStereo = powerDb(52500.0)
        println(
            "57 kHz level $rds dB; 52.5 kHz stereo sideband $upperStereo dB; rejection ${rds-upperStereo} dB"
        )
        assertTrue(rds - upperStereo > 45f, "Insufficient 52.5 kHz stereo rejection")
    }

    @Test
    fun weakRdsWithStrongStereoAndNoiseDecodes() {
        for (filename in listOf("mpx_weak_stereo.wav", "mpx_weak_stereo_offset.wav")) {
            val events = run(1717, filename)
            val valid = events.filterIsInstance<RdsEvent.Status>().maxOf { it.validGroups }
            val station =
                events.filterIsInstance<RdsEvent.Station>().firstOrNull { e ->
                    !e.value.stale &&
                        e.value.pi == 0xD3C2 &&
                        e.value.psComplete &&
                        e.value.ps == "TEST FM" &&
                        e.value.radioTextComplete &&
                        e.value.radioText == "HELLO FROM ZARE RDS" &&
                        e.value.pty == 10 &&
                        e.value.tp == true &&
                        e.value.ta == false
                } ?: fail("No complete RDS station in weak MPX fixture $filename")
            assertTrue(valid >= 25, "Only $valid validated groups in $filename")
            assertNotNull(station.provenance.sourceSampleIndex)
        }
    }

    @Test
    fun mpxFixtureDecodesAllFields() {
        val events = run(2048)
        val station =
            events.filterIsInstance<RdsEvent.Station>().firstOrNull {
                it.value.psComplete && it.value.radioTextComplete && !it.value.stale
            } ?: fail("No complete RDS station")
        assertEquals(0xD3C2, station.value.pi)
        assertEquals("TEST FM", station.value.ps)
        assertEquals("HELLO FROM ZARE RDS", station.value.radioText)
        assertEquals(10, station.value.pty)
        assertEquals(true, station.value.tp)
        assertEquals(false, station.value.ta)
        assertEquals(256000, station.provenance.sourceSampleRate)
        assertNotNull(station.provenance.recoveredMpxSample)
        assertTrue(station.provenance.sourceSampleIndex!! >= 1_234_000)
        assertEquals("eof", events.filterIsInstance<RdsEvent.Status>().last().reason)
        assertTrue(events.filterIsInstance<RdsEvent.Station>().last().value.stale)
    }

    @Test
    fun outputAndClockAreIndependentOfBlockBoundaries() {
        assertEquals(run(4096), run(137))
        assertEquals(run(1_729), run(13_777))
    }

    @Test
    fun streamingFIRRejectsAliasing114kOnto57k() {
        fun power(freq: Double): Double {
            var sum = 0.0
            var count = 0
            val src = RdsMpxResampler { block, _, n ->
                for (i in 0 until n) {
                    sum += block[i] * block[i]
                    count++
                }
            }
            val input = FloatArray(256000) { i -> cos(2.0 * PI * freq * i / 256000.0).toFloat() }
            var p = 0
            while (p < input.size) {
                val size = minOf(1039, input.size - p)
                src.accept(input.copyOfRange(p, p + size), p.toLong())
                p += size
            }
            src.finish()
            assertEquals(171000, src.producedSamples)
            return sum / count
        }
        val retained = power(57000.0)
        val rejected = power(114000.0)
        val attenuationDb = 10 * log10(retained / rejected)
        println("FIR 114 kHz -> 57 kHz alias attenuation: %.1f dB".format(attenuationDb))
        assertTrue(attenuationDb > 55.0, "114 kHz alias rejection $attenuationDb dB")
    }

    @Test
    fun charsetUsesRdsNotLatin1() {
        assertEquals('¤', RdsCharset.decode(0x24))
        assertEquals('$', RdsCharset.decode(0xAB))
        assertEquals('é', RdsCharset.decode(0x82))
        assertEquals('ñ', RdsCharset.decode(0x9A))
        assertEquals('\uFFFD', RdsCharset.decode(0))
    }

    @Test
    fun lossOfGroupsExpiresStationAndDoesNotGenerateFalseNewText() {
        fun block(word: Int, offset: Int): List<Byte> {
            val payload = word shl 10
            val value = payload or (RdsCheck.remainder(payload) xor offset)
            return (25 downTo 0).map { ((value ushr it) and 1).toByte() }
        }
        val group =
            (block(0xAAAA, 0xfc) + block(0x0000, 0x198) + block(0, 0x168) + block(0x4142, 0x1B4))
                .toByteArray()
        val events = mutableListOf<RdsEvent>()
        val bits = RdsBitstreamEngine(events::add)
        bits.start(MpxOrigin("station", "seg", 0, 171000))
        bits.bits(group)
        assertTrue(events.filterIsInstance<RdsEvent.Status>().last().locked)
        bits.bits(ByteArray(5000))
        assertFalse(events.filterIsInstance<RdsEvent.Status>().last().locked)
        assertTrue(events.filterIsInstance<RdsEvent.Station>().last().value.stale)
        val count = events.filterIsInstance<RdsEvent.Station>().size
        var seed = 0x1234567
        val randomNoise =
            ByteArray(30000) {
                seed = seed xor (seed shl 13)
                seed = seed xor (seed ushr 17)
                seed = seed xor (seed shl 5)
                (seed and 1).toByte()
            }
        bits.bits(randomNoise)
        assertEquals(count, events.filterIsInstance<RdsEvent.Station>().size)
    }

    @Test
    fun unsupportedRateAndMalformedBlockDoNotBindClock() {
        val events = mutableListOf<RdsEvent>()
        val p = RdsMpxPipeline(events::add)
        assertFailsWith<IllegalArgumentException> { p.start("x", "y", 0, 64000) }
        p.start("x", "y", 5000)
        assertFailsWith<IllegalArgumentException> { p.accept(floatArrayOf(0f, Float.NaN), 5000) }
        p.accept(floatArrayOf(0f, 0f), 5000)
        assertFailsWith<IllegalArgumentException> { p.accept(floatArrayOf(0f), 6000) }
        p.gap("gap")
        assertFailsWith<IllegalStateException> { p.accept(floatArrayOf(0f), 6000) }
        p.start("x", "new", 6000)
        p.accept(floatArrayOf(0f), 6000)
        p.endOfInput()
        p.close()
    }

    @Test
    fun noSignalAndNoiseAfterStationExpireWithoutInventedText() {
        val noise =
            FloatArray(256000 * 3) { i ->
                // Repeatable bounded pseudo-noise; distinct from the RDS waveform.
                val x = (i.toLong() * 1103515245L + 12345L) and 0x7fffffffL
                ((x / 1073741824.0) - 1.0).toFloat() * 0.22f
            }
        fun drain(data: FloatArray, offset: Long, consumer: (FloatArray, Long) -> Unit) {
            var i = 0
            while (i < data.size) {
                val n = minOf(4096, data.size - i)
                consumer(data.copyOfRange(i, i + n), offset + i)
                i += n
            }
        }
        val emptyEvents = mutableListOf<RdsEvent>()
        RdsMpxPipeline(emptyEvents::add).use { p ->
            p.start("noise", "one", 0)
            drain(noise, 0) { v, t -> p.accept(v, t) }
            p.endOfInput()
        }
        assertTrue(emptyEvents.none { it is RdsEvent.Station })
        val events = mutableListOf<RdsEvent>()
        val recorded = fixture()
        RdsMpxPipeline(events::add).use { p ->
            p.start("station", "two", 10_000)
            drain(recorded, 10_000) { v, t -> p.accept(v, t) }
            drain(noise, 10_000L + recorded.size) { v, t -> p.accept(v, t) }
            assertTrue(events.filterIsInstance<RdsEvent.Station>().any { it.value.psComplete })
            assertTrue(events.filterIsInstance<RdsEvent.Station>().last().value.stale)
            assertFalse(events.filterIsInstance<RdsEvent.Status>().last().locked)
        }
    }

    @Test
    fun retuneDuringSlowObserverCannotMakeOldEpochCurrent() {
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val seen = CopyOnWriteArrayList<RdsMpxWorker.RdsWorkerResult>()
        val worker = RdsMpxWorker { result ->
            if (result is RdsMpxWorker.RdsWorkerResult.Clear && result.epoch == 1L) {
                entered.countDown()
                release.await(2, java.util.concurrent.TimeUnit.SECONDS)
            }
            seen.add(result)
        }
        try {
            val first = worker.start("source", "old", 100)
            assertTrue(entered.await(2, java.util.concurrent.TimeUnit.SECONDS))
            val latest = worker.start("source", "new", 200)
            assertFalse(worker.isCurrent(first))
            release.countDown()
            val until = System.nanoTime() + 2_000_000_000L
            while (seen.none { it.epoch == latest } && System.nanoTime() < until) Thread.sleep(5)
            assertTrue(seen.any { it.epoch == latest })
            // In-flight callbacks can finish late, but cannot pass host generation check.
            assertTrue(seen.filter { worker.isCurrent(it.epoch) }.all { it.epoch == latest })
        } finally {
            release.countDown()
            worker.close()
        }
    }

    @Test
    fun workerQueueOverflowInvalidatesEpochAndNeverRejoins() {
        val results = CopyOnWriteArrayList<RdsMpxWorker.RdsWorkerResult>()
        val w = RdsMpxWorker(results::add)
        try {
            val old = w.start("first", "one", 20)
            assertTrue(w.offer(FloatArray(32), 20))
            assertFalse(w.offer(FloatArray(5000), 52))
            assertFalse(w.isCurrent(old))
            val newer = w.start("next", "two", 100_000)
            assertTrue(w.isCurrent(newer))
            assertTrue(w.offer(FloatArray(32), 100_000))
            Thread.sleep(100)
            // Even if an old callback was already posted, consumer checks epoch.
            val current = results.filter { w.isCurrent(it.epoch) }
            assertTrue(current.all { it.epoch == newer })
            assertTrue(w.pendingChunks <= RdsMpxWorker.MAX_PENDING_CHUNKS + 2)
        } finally {
            w.close()
        }
    }

    @Test
    fun firstSourceBlockMustMatchDeclaredOriginEvenAfterEmptyInput() {
        RdsMpxPipeline {}
            .use { p ->
                p.start("source", "origin", 1234)
                assertFailsWith<IllegalArgumentException> { p.accept(floatArrayOf(0f), 1235) }
                p.accept(FloatArray(0), 1234)
                assertFailsWith<IllegalArgumentException> { p.accept(floatArrayOf(0f), 1235) }
                p.accept(floatArrayOf(0f), 1234)
                p.endOfInput()
            }
    }

    @Test
    fun extendedCharactersMatchPublishedEncoderTable() {
        // Pira READBEST 1.5 section 4.2, page 26: cases mis-mapped in handoff.
        val expected =
            mapOf(
                0x8d to 'β',
                0x8e to '¡',
                0xa0 to 'ª',
                0xa4 to 'Ğ',
                0xa9 to '€',
                0xb0 to 'º',
                0xb7 to 'ű',
                0xcf to 'Ŀ',
                0xde to 'đ',
                0xe4 to 'ŷ',
                0xe5 to 'Ý',
                0xe8 to 'Þ',
                0xe9 to 'Ŋ',
                0xff to 'ħ',
                0x5e to '―',
                0x60 to '‖',
            )
        for ((code, glyph) in expected) assertEquals(glyph, RdsCharset.decode(code))
    }
}
