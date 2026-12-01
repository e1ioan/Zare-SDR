package dev.carpathian.sdr.core.decoders

import dev.carpathian.sdr.core.WavPcmReader
import java.io.File
import javax.imageio.ImageIO
import kotlin.math.abs
import kotlin.random.Random
import kotlin.test.*

class RobotSstvTest {
    private fun decode(
        mode: Int,
        chunk: Int = 701,
        start: Double = 0.0,
        stop: Double = Double.MAX_VALUE,
        selected: SstvMode = SstvMode.AUTO,
        noise: Boolean = false,
        trim: Int = 0,
    ): List<DecoderOutput> {
        val out = mutableListOf<DecoderOutput>()
        val s =
            SstvDecoder(selected).open { o ->
                if (o is DecoderOutput.Image && o.disposition == Disposition.PROGRESS)
                    out.removeAll {
                        it is DecoderOutput.Image &&
                            it.kind == o.kind &&
                            it.disposition == Disposition.PROGRESS
                    }
                out.add(o)
            }
        val rng = Random(716)
        WavPcmReader(File(javaClass.getResource("/decoders/robot$mode-16000.wav")!!.toURI())).use {
            r ->
            val b = FloatArray(2048)
            s.reset(DecoderClock(16000, 16000, 0), "test")
            while (true) {
                val first = r.positionFrames
                val limit =
                    minOf(
                        r.info.frames - trim,
                        if (stop.isFinite() && stop < 1e8) (stop * 16000).toLong()
                        else Long.MAX_VALUE,
                    )
                if (first >= limit) break
                val n = r.read(b, minOf(chunk, (limit - first).toInt()))
                if (n == 0) break
                if (first < start * 16000) continue
                repeat(n) { i ->
                    val t = (first + i) / 16000.0
                    if (noise)
                        b[i] =
                            if (t in 4.0..5.2) rng.nextFloat() * .5f - .25f
                            else b[i] + rng.nextFloat() * .18f - .09f
                }
                s.process(b, n, first)
            }
            s.endOfInput()
            s.endOfInput()
            s.close()
        }
        return out
    }

    @Test
    fun independentRobotFixturesDecodeColorsAndFinalRowsAtExactEof() {
        for (mode in listOf(36, 72)) {
            val events = decode(mode)
            assertEquals(
                listOf("Robot$mode"),
                events.filterIsInstance<DecoderOutput.Detected>().map { it.mode },
            )
            val image =
                events.filterIsInstance<DecoderOutput.Image>().last { it.kind == ImageKind.FRAME }
            println(
                "Robot$mode ${image.disposition} rows=${image.frame.rows} reason=${image.reason}"
            )
            assertTrue(image.lastTick <= if (mode == 36) 590560 else 1166560)
            assertEquals(240, image.frame.rows)
            assertEquals(Disposition.COMPLETE, image.disposition)
            val expected = ImageIO.read(javaClass.getResource("/decoders/robot-expected.png"))
            var worst = 0
            for (y in 10..230 step 30) for (x in 20..300 step 40) for (shift in
                listOf(0, 8, 16)) worst =
                maxOf(
                    worst,
                    abs(
                        (image.frame.pixel(x, y) ushr shift and 255) -
                            (expected.getRGB(x, y) ushr shift and 255)
                    ),
                )
            assertTrue(worst <= 30, "Robot$mode RGB error $worst")
        }
    }

    @Test
    fun sourceChunkBoundariesDoNotChangeRobotPixels() {
        for (mode in listOf(36, 72)) {
            fun pixels(chunk: Int) =
                decode(mode, chunk)
                    .filterIsInstance<DecoderOutput.Image>()
                    .last { it.kind == ImageKind.FRAME }
                    .frame
                    .copyPixels()
            assertContentEquals(pixels(137), pixels(2048))
        }
    }

    @Test
    fun headerlessNoisyReceptionKeepsDrawingAndReacquiresBothModes() {
        for (mode in listOf(36, 72)) {
            val events = decode(mode, start = 2.0, stop = 12.0, noise = true)
            assertTrue(
                events.filterIsInstance<DecoderOutput.Detected>().any { it.mode == "Robot$mode" }
            )
            val scope =
                events.filterIsInstance<DecoderOutput.Image>().last {
                    it.kind == ImageKind.RECOVERY_SCOPE
                }
            assertTrue(scope.lastTick > 11 * 16000)
            assertTrue(scope.frame.copyPixels().distinct().size > 100)
            val expected = ImageIO.read(javaClass.getResource("/decoders/robot-expected.png"))
            var matching = 0
            for (y in 368 until 496) {
                val best =
                    (0 until 8).minOf { band ->
                        (0 until 8).sumOf { col ->
                            val a = scope.frame.pixel(40 + col * 80, y)
                            val b = expected.getRGB(20 + col * 40, band * 30)
                            listOf(0, 8, 16).sumOf { shift ->
                                abs((a ushr shift and 255) - (b ushr shift and 255))
                            }
                        }
                    }
                if (best < 8 * 3 * 30) matching++
            }
            assertTrue(
                matching >= 32,
                "Only $matching recovered rows match the transmitted color pattern",
            )
            assertTrue(
                events.none { it is DecoderOutput.Image && it.disposition == Disposition.COMPLETE }
            )
        }
    }

    @Test
    fun damagedHeaderFrameIsPartialAndTruncationNeverComplete() {
        for (mode in listOf(36, 72)) {
            val events = decode(mode, noise = true)
            val frame =
                events.filterIsInstance<DecoderOutput.Image>().last { it.kind == ImageKind.FRAME }
            assertEquals(Disposition.PARTIAL, frame.disposition)
            assertTrue(frame.reason.contains("missing sync"))
            assertTrue(
                decode(mode, trim = 64).none {
                    it is DecoderOutput.Image && it.disposition == Disposition.COMPLETE
                }
            )
            assertTrue(
                decode(mode, stop = 3.0).none {
                    it is DecoderOutput.Image && it.disposition == Disposition.COMPLETE
                }
            )
        }
    }

    @Test
    fun manualModeDrawsNoiseWithoutFalseFrameOrDetection() {
        for (mode in listOf(SstvMode.ROBOT36, SstvMode.ROBOT72, SstvMode.PD120, SstvMode.PD180)) {
            val events = mutableListOf<DecoderOutput>()
            val s = SstvDecoder(mode).open(events::add)
            s.reset(DecoderClock(16000, 16000, 0), "noise")
            val rng = Random(36)
            repeat(40) { i ->
                s.process(FloatArray(2048) { rng.nextFloat() * .1f - .05f }, 2048, i * 2048L)
            }
            s.endOfInput()
            s.close()
            assertTrue(
                events.any { it is DecoderOutput.Image && it.kind == ImageKind.RECOVERY_SCOPE }
            )
            assertTrue(
                events.none {
                    it is DecoderOutput.Detected ||
                        it is DecoderOutput.Image && it.disposition == Disposition.COMPLETE
                }
            )
        }
    }

    @Test
    fun pdRecoveryWorksWithoutVisAndStrictFramesRetainExactEofCompletion() {
        for (mode in listOf(120, 180)) {
            fun run(headerless: Boolean): List<DecoderOutput> {
                val events = mutableListOf<DecoderOutput>()
                val s =
                    SstvDecoder().open { o ->
                        if (o is DecoderOutput.Image && o.disposition == Disposition.PROGRESS)
                            events.removeAll {
                                it is DecoderOutput.Image &&
                                    it.kind == o.kind &&
                                    it.disposition == Disposition.PROGRESS
                            }
                        events.add(o)
                    }
                WavPcmReader(File(javaClass.getResource("/decoders/pd$mode-44100.wav")!!.toURI()))
                    .use { r ->
                        s.reset(DecoderClock(44100, 16000, 0), "PD test")
                        var converter: PcmRateConverter? = null
                        val pcm = FloatArray(2048)
                        val rng = Random(180)
                        while (true) {
                            val first = r.positionFrames
                            val n = r.read(pcm)
                            if (n == 0) break
                            if (headerless && first < 2 * 44100) continue
                            if (headerless && first > 12 * 44100) break
                            if (headerless)
                                repeat(n) { i ->
                                    val t = (first + i) / 44100.0
                                    pcm[i] =
                                        if (t in 4.0..5.2) rng.nextFloat() * .5f - .25f
                                        else pcm[i] + rng.nextFloat() * .12f - .06f
                                }
                            if (converter == null) {
                                s.reset(DecoderClock(44100, 16000, first), "PD test start")
                                converter = PcmRateConverter(44100, 16000, first, s::process)
                            }
                            converter!!.process(pcm, n, first)
                        }
                        converter?.finish()
                        s.endOfInput()
                        s.close()
                    }
                return events
            }
            val recovery = run(true)
            assertTrue(
                recovery.filterIsInstance<DecoderOutput.Detected>().any { it.mode == "PD$mode" }
            )
            val scope =
                recovery.filterIsInstance<DecoderOutput.Image>().last {
                    it.kind == ImageKind.RECOVERY_SCOPE
                }
            assertTrue(scope.lastTick > 11 * 16000)
            assertTrue(
                recovery.none {
                    it is DecoderOutput.Image && it.disposition == Disposition.COMPLETE
                }
            )
            val frame =
                run(false).filterIsInstance<DecoderOutput.Image>().single {
                    it.disposition == Disposition.COMPLETE
                }
            assertEquals("PD$mode", frame.frame.mode)
            assertEquals(496, frame.frame.rows)
        }
    }

    @Test
    fun nextRobotHeaderRetainsInterruptedFrameAndAutoChangesMode() {
        val events = mutableListOf<DecoderOutput>()
        val session = SstvDecoder().open(events::add)
        session.reset(DecoderClock(16000, 16000, 0), "mixed")
        var tick = 0L
        for (mode in listOf(36, 72)) WavPcmReader(
                File(javaClass.getResource("/decoders/robot$mode-16000.wav")!!.toURI())
            )
            .use { r ->
                val pcm = FloatArray(701)
                val limit = if (mode == 36) 48000L else r.info.frames
                while (r.positionFrames < limit) {
                    val n = r.read(pcm, minOf(pcm.size, (limit - r.positionFrames).toInt()))
                    session.process(pcm, n, tick)
                    tick += n
                }
            }
        session.endOfInput()
        session.close()
        assertEquals(
            listOf("Robot36", "Robot72"),
            events.filterIsInstance<DecoderOutput.Detected>().map { it.mode },
        )
        assertTrue(
            events.any {
                it is DecoderOutput.Image &&
                    it.frame.mode == "Robot36" &&
                    it.disposition == Disposition.PARTIAL
            }
        )
        assertEquals(
            240,
            events
                .filterIsInstance<DecoderOutput.Image>()
                .single { it.disposition == Disposition.COMPLETE }
                .frame
                .rows,
        )
    }

    @Test
    fun fixed64000SourceClockConvertsBeforeRobotAndNeverUsesPlaybackClock() {
        val events = mutableListOf<DecoderOutput>()
        val session = SstvDecoder().open(events::add)
        val origin = 123L
        session.reset(DecoderClock(64000, 16000, origin), "live rate")
        val converter = PcmRateConverter(64000, 16000, origin, session::process)
        var tick = origin
        WavPcmReader(File(javaClass.getResource("/decoders/robot36-16000.wav")!!.toURI())).use { r
            ->
            val b = FloatArray(137)
            while (r.positionFrames < 16000 * 4) {
                val n = r.read(b)
                val upsampled = FloatArray(n * 4) { b[it / 4] }
                converter.process(upsampled, upsampled.size, tick)
                tick += upsampled.size
            }
        }
        converter.finish()
        session.endOfInput()
        session.close()
        val frame =
            events.filterIsInstance<DecoderOutput.Image>().last { it.kind == ImageKind.FRAME }
        assertEquals("Robot36", frame.frame.mode)
        assertTrue(frame.frame.rows >= 16)
        assertEquals(64000, frame.sourceClock.sourceRate)
        assertEquals(origin, frame.sourceClock.sourceFirstSample)
        assertTrue(frame.sourceClock.sourcePosition(frame.lastTick) <= tick)
        assertEquals(Disposition.PARTIAL, frame.disposition)
    }
}
