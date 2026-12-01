package dev.carpathian.sdr.core.decoders

import dev.carpathian.sdr.core.WavPcmReader
import java.io.File
import javax.imageio.ImageIO
import kotlin.math.abs
import kotlin.random.Random
import kotlin.test.*

class MartinScottieTest {
    private val modes =
        listOf(SstvMode.MARTIN_M1, SstvMode.MARTIN_M2, SstvMode.SCOTTIE_S1, SstvMode.SCOTTIE_S2)

    private fun fixture(mode: SstvMode) =
        File(
            javaClass
                .getResource("/decoders/${mode.label.lowercase().replace(' ','-')}-16000.wav")!!
                .toURI()
        )

    private fun decode(
        mode: SstvMode,
        selected: SstvMode = SstvMode.AUTO,
        chunk: Int = 701,
        skip: Int = 0,
        trim: Int = 0,
        limit: Int = Int.MAX_VALUE,
        noisy: Boolean = false,
    ): List<DecoderOutput> {
        val events = mutableListOf<DecoderOutput>()
        val rng = Random(891)
        val session =
            SstvDecoder(selected).open { o ->
                if (o is DecoderOutput.Image && o.disposition == Disposition.PROGRESS)
                    events.removeAll {
                        it is DecoderOutput.Image &&
                            it.kind == o.kind &&
                            it.disposition == Disposition.PROGRESS
                    }
                events.add(o)
            }
        WavPcmReader(fixture(mode)).use { r ->
            val origin = skip.toLong()
            session.reset(DecoderClock(16000, 16000, origin), "fixture")
            val b = FloatArray(2048)
            var started = false
            val end = minOf(r.info.frames - trim, limit.toLong())
            while (r.positionFrames < end) {
                val first = r.positionFrames
                val n = r.read(b, minOf(chunk, (end - first).toInt()))
                if (first < origin) continue
                repeat(n) { i ->
                    if (noisy)
                        b[i] =
                            if ((first + i) in 64000L..83200L) rng.nextFloat() * .5f - .25f
                            else b[i] + rng.nextFloat() * .16f - .08f
                }
                if (!started) {
                    session.reset(DecoderClock(16000, 16000, first), "start")
                    started = true
                }
                session.process(b, n, first)
            }
            session.endOfInput()
            session.endOfInput()
            session.close()
        }
        return events
    }

    @Test
    fun independentEncoderFixturesHaveCorrectModeColorsGeometryAndAll256RowsAtEof() {
        val expected = ImageIO.read(javaClass.getResource("/decoders/martin-scottie-expected.png"))
        for (mode in modes) {
            val events = decode(mode)
            assertEquals(
                listOf(mode.label),
                events.filterIsInstance<DecoderOutput.Detected>().map { it.mode },
                mode.label,
            )
            val image =
                events.filterIsInstance<DecoderOutput.Image>().last { it.kind == ImageKind.FRAME }
            println("${mode.label} ${image.disposition} ${image.frame.rows} rows ${image.reason}")
            assertEquals(Disposition.COMPLETE, image.disposition, mode.label)
            assertEquals(256, image.frame.rows)
            assertEquals(320, image.frame.width)
            assertEquals(256, image.frame.height)
            // Include first and last rows: Scottie must not insert a header-colored row.
            var worst = 0
            for (y in listOf(0, 1, 16, 48, 80, 112, 144, 176, 208, 240, 254, 255)) for (x in
                20..300 step 40) for (shift in listOf(0, 8, 16)) worst =
                maxOf(
                    worst,
                    abs(
                        (image.frame.pixel(x, y) ushr shift and 255) -
                            (expected.getRGB(x, y) ushr shift and 255)
                    ),
                )
            assertTrue(worst <= 30, "${mode.label} RGB interior error $worst")
        }
    }

    @Test
    fun sourceChunkingAndManualSelectionKeepIdenticalAlignedPixels() {
        for (mode in modes) {
            fun frame(selected: SstvMode, chunk: Int) =
                decode(mode, selected, chunk)
                    .filterIsInstance<DecoderOutput.Image>()
                    .last { it.kind == ImageKind.FRAME }
                    .frame
                    .copyPixels()
            assertContentEquals(frame(SstvMode.AUTO, 137), frame(mode, 2048), mode.label)
        }
    }

    @Test
    fun truncationAndLostSyncNeverProduceCompleteFrames() {
        for (mode in modes) {
            assertTrue(
                decode(mode, trim = 128).none {
                    it is DecoderOutput.Image && it.disposition == Disposition.COMPLETE
                },
                mode.label,
            )
            val noisy = decode(mode, noisy = true)
            assertTrue(
                noisy.any {
                    it is DecoderOutput.Image &&
                        it.kind == ImageKind.FRAME &&
                        it.disposition == Disposition.PARTIAL
                },
                mode.label,
            )
            assertTrue(
                noisy.none { it is DecoderOutput.Image && it.disposition == Disposition.COMPLETE },
                mode.label,
            )
        }
    }

    @Test
    fun headerlessNoisyAutoAndManualRecoveryContinueAfterFade() {
        val expected = ImageIO.read(javaClass.getResource("/decoders/martin-scottie-expected.png"))
        for (mode in modes) for (selected in listOf(SstvMode.AUTO, mode)) {
            val events = decode(mode, selected, skip = 50192, limit = 320000, noisy = true)
            assertTrue(
                events.any { it is DecoderOutput.Detected && it.mode == mode.label },
                "${mode.label} $selected",
            )
            val scope =
                events.filterIsInstance<DecoderOutput.Image>().last {
                    it.kind == ImageKind.RECOVERY_SCOPE
                }
            assertTrue(scope.lastTick > 19 * 16000)
            var matches = 0
            for (y in 0 until 496) if (
                (0 until 8).any { band ->
                    (0 until 8).sumOf { col ->
                        val a = scope.frame.pixel(40 + col * 80, y)
                        val b = expected.getRGB(20 + col * 40, band * 32)
                        listOf(0, 8, 16).sumOf { shift ->
                            abs((a ushr shift and 255) - (b ushr shift and 255))
                        }
                    } < 8 * 3 * 35
                }
            )
                matches++
            println("${mode.label} $selected recovered pattern rows=$matches")
            assertTrue(matches >= 32, "${mode.label} $selected only $matches matching scope rows")
            assertTrue(
                events.none { it is DecoderOutput.Image && it.disposition == Disposition.COMPLETE }
            )
        }
    }

    @Test
    fun switchingBetweenRgbModesPreservesInterruptedFrameAndNewFrameIdentity() {
        val events = mutableListOf<DecoderOutput>()
        val session =
            SstvDecoder().open { event ->
                if (event !is DecoderOutput.Image || event.disposition != Disposition.PROGRESS)
                    events.add(event)
            }
        session.reset(DecoderClock(16000, 16000, 9123), "mixed RGB")
        var tick = 9123L
        for ((index, mode) in modes.withIndex()) WavPcmReader(fixture(mode)).use { r ->
            val b = FloatArray(701)
            val end = if (index == modes.lastIndex) r.info.frames else 64000L
            while (r.positionFrames < end) {
                val n = r.read(b, minOf(b.size, (end - r.positionFrames).toInt()))
                session.process(b, n, tick)
                tick += n
            }
        }
        session.endOfInput()
        session.close()
        assertEquals(
            modes.map { it.label },
            events.filterIsInstance<DecoderOutput.Detected>().map { it.mode },
        )
        for (mode in modes.dropLast(1)) assertTrue(
            events.any {
                it is DecoderOutput.Image &&
                    it.frame.mode == mode.label &&
                    it.disposition == Disposition.PARTIAL
            },
            mode.label,
        )
        val image =
            events.filterIsInstance<DecoderOutput.Image>().single {
                it.disposition == Disposition.COMPLETE
            }
        assertEquals("Scottie S2", image.frame.mode)
        assertEquals(256, image.frame.rows)
        assertTrue(image.lastTick < tick)
    }

    @Test
    fun noiseScopeAndEofNearBufferBoundaryNeverCreateAnAlignedFrame() {
        for (mode in modes) {
            val events = mutableListOf<DecoderOutput>()
            val session =
                SstvDecoder(mode).open { o ->
                    if (o is DecoderOutput.Image) events.removeAll { it is DecoderOutput.Image }
                    events.add(o)
                }
            session.reset(DecoderClock(16000, 16000, 0), "noise boundary")
            val rng = Random(451)
            var tick = 0L
            val end = 7 * 16000L - 8
            while (tick < end) {
                val n = minOf(997, (end - tick).toInt())
                session.process(FloatArray(n) { rng.nextFloat() * .1f - .05f }, n, tick)
                tick += n
            }
            session.endOfInput()
            session.close()
            assertTrue(
                events.any { it is DecoderOutput.Image && it.kind == ImageKind.RECOVERY_SCOPE },
                mode.label,
            )
            assertTrue(
                events.none {
                    it is DecoderOutput.Detected ||
                        it is DecoderOutput.Image && it.kind == ImageKind.FRAME
                },
                mode.label,
            )
            assertTrue(events.filterIsInstance<DecoderOutput.Image>().all { it.lastTick < end })
        }
    }
}
