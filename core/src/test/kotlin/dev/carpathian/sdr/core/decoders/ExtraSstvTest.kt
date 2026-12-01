package dev.carpathian.sdr.core.decoders

import dev.carpathian.sdr.core.WavPcmReader
import java.io.File
import javax.imageio.ImageIO
import kotlin.math.abs
import kotlin.random.Random
import kotlin.test.*

class ExtraSstvTest {
    private val modes =
        listOf(SstvMode.PD50, SstvMode.PD90, SstvMode.SCOTTIE_DX, SstvMode.WRAASE_SC2_180)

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
        limit: Long = Long.MAX_VALUE,
        noisy: Boolean = false,
    ): List<DecoderOutput> {
        val events = mutableListOf<DecoderOutput>()
        val rng = Random(571)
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
            val b = FloatArray(2048)
            var started = false
            val end = minOf(r.info.frames - trim, limit)
            while (r.positionFrames < end) {
                val first = r.positionFrames
                val n = r.read(b, minOf(chunk, (end - first).coerceAtMost(2048).toInt()))
                if (first < skip) continue
                if (!started) {
                    session.reset(DecoderClock(16000, 16000, first), "fixture")
                    started = true
                }
                repeat(n) { i ->
                    if (noisy)
                        b[i] =
                            if ((first + i) in 64000L..83200L) rng.nextFloat() * .5f - .25f
                            else b[i] + rng.nextFloat() * .16f - .08f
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
    fun independentFixturesDecodeColorsFirstLastRowsAndExactEof() {
        val expected = ImageIO.read(javaClass.getResource("/decoders/extra-sstv-expected.png"))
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
            assertEquals(320, image.frame.width)
            assertEquals(256, image.frame.height)
            assertEquals(256, image.frame.rows)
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
            assertTrue(worst <= 30, "${mode.label} RGB error $worst")
            val end = WavPcmReader(fixture(mode)).use { it.info.frames }
            assertTrue(image.lastTick < end)
        }
    }

    @Test
    fun manualModeAndChunkBoundariesProduceIdenticalAlignedPixels() {
        for (mode in modes) {
            fun pixels(selected: SstvMode, chunk: Int) =
                decode(mode, selected, chunk)
                    .filterIsInstance<DecoderOutput.Image>()
                    .last { it.kind == ImageKind.FRAME }
                    .frame
                    .copyPixels()
            assertContentEquals(pixels(SstvMode.AUTO, 137), pixels(mode, 2048), mode.label)
        }
    }

    @Test
    fun truncationAndFadesStayPartialNeverComplete() {
        for (mode in modes) {
            for (events in listOf(decode(mode, trim = 128), decode(mode, noisy = true))) {
                assertTrue(
                    events.any {
                        it is DecoderOutput.Image &&
                            it.kind == ImageKind.FRAME &&
                            it.disposition == Disposition.PARTIAL
                    },
                    mode.label,
                )
                assertTrue(
                    events.none {
                        it is DecoderOutput.Image && it.disposition == Disposition.COMPLETE
                    },
                    mode.label,
                )
            }
        }
    }

    @Test
    fun headerlessNoisyAutoAndManualRecoveryRetainRecognizableContentAfterFade() {
        val expected = ImageIO.read(javaClass.getResource("/decoders/extra-sstv-expected.png"))
        for (mode in modes) for (selected in listOf(SstvMode.AUTO, mode)) {
            val events = decode(mode, selected, skip = 50192, limit = 24 * 16000, noisy = true)
            assertTrue(
                events.any { it is DecoderOutput.Detected && it.mode == mode.label },
                "${mode.label} $selected not acquired",
            )
            val scope =
                events.filterIsInstance<DecoderOutput.Image>().last {
                    it.kind == ImageKind.RECOVERY_SCOPE
                }
            assertEquals(mode.label, scope.frame.mode)
            assertTrue(scope.lastTick > 23 * 16000)
            var matches = 0
            for (y in 0 until 496) if (
                (0 until 8).any { band ->
                    (0 until 8).sumOf { col ->
                        val a = scope.frame.pixel(40 + col * 80, y)
                        val b = expected.getRGB(20 + col * 40, band * 32)
                        listOf(0, 8, 16).sumOf { shift ->
                            abs((a ushr shift and 255) - (b ushr shift and 255))
                        }
                    } < 8 * 3 * 45
                }
            )
                matches++
            println("${mode.label} $selected recovered pattern rows=$matches")
            assertTrue(matches >= 24, "${mode.label} $selected only $matches matching scope rows")
            assertTrue(
                events.none { it is DecoderOutput.Image && it.disposition == Disposition.COMPLETE }
            )
        }
    }

    @Test
    fun noiseOnlyDoesNotCreateAlignedOrCompleteFramesInNewModes() {
        for (mode in modes) {
            val events = mutableListOf<DecoderOutput>()
            val rng = Random(991)
            val s =
                SstvDecoder(mode).open { o ->
                    if (o is DecoderOutput.Image) events.removeAll { it is DecoderOutput.Image }
                    events.add(o)
                }
            s.reset(DecoderClock(16000, 16000, 0), "noise")
            repeat(80) { i ->
                s.process(FloatArray(997) { rng.nextFloat() * .1f - .05f }, 997, i * 997L)
            }
            s.endOfInput()
            s.close()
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
        }
    }

    @Test
    fun sharedQueuedHostDecodesNewModesWithNonzeroSourceClockAndNoDrops() {
        for (mode in modes) DecoderHost().use { host ->
            val h = host.start(SstvDecoder(), 128)
            val origin = 12345L
            var complete: DecoderOutput.Image? = null
            var scopes = 0
            fun consume() {
                h.drainOutputs().forEach { event ->
                    if (event is DecoderOutput.Image) {
                        if (event.kind == ImageKind.RECOVERY_SCOPE) scopes++
                        if (event.disposition == Disposition.COMPLETE) {
                            assertNull(complete)
                            complete = event
                        }
                    }
                }
            }
            var end = origin
            WavPcmReader(fixture(mode)).use { r ->
                val b = FloatArray(2048)
                while (true) {
                    val first = r.positionFrames + origin
                    val n = r.read(b)
                    if (n == 0) break
                    while (!h.canAcceptBlock) {
                        assertNull(h.failure)
                        assertFalse(h.terminated)
                        consume()
                        Thread.sleep(1)
                    }
                    assertTrue(h.offer(b, n, first, 16000))
                    end = first + n
                    consume()
                }
            }
            h.finish()
            assertTrue(h.awaitClosed(5000))
            consume()
            assertNull(h.failure)
            val image = assertNotNull(complete, mode.label)
            assertEquals(mode.label, image.frame.mode)
            assertEquals(256, image.frame.rows)
            assertEquals(origin, image.sourceClock.sourceFirstSample)
            assertTrue(image.lastTick < end)
            assertTrue(image.firstTick >= origin)
            assertEquals(0L, h.droppedBlocks.get())
            assertTrue(scopes > 0)
        }
    }

    @Test
    fun mixedNewModeTransmissionsKeepNamesFrameIdentityAndPartialStatus() {
        val events = mutableListOf<DecoderOutput>()
        val session =
            SstvDecoder().open { o ->
                if (o !is DecoderOutput.Image || o.disposition != Disposition.PROGRESS)
                    events.add(o)
            }
        val origin = 9001L
        var tick = origin
        session.reset(DecoderClock(16000, 16000, origin), "mixed new modes")
        for ((index, mode) in modes.withIndex()) {
            WavPcmReader(fixture(mode)).use { r ->
                val end = if (index == modes.lastIndex) r.info.frames else 12 * 16000L
                val b = FloatArray(701)
                while (r.positionFrames < end) {
                    val n = r.read(b, minOf(b.size, (end - r.positionFrames).toInt()))
                    session.process(b, n, tick)
                    tick += n
                }
            }
            if (index < modes.lastIndex)
                repeat(16) {
                    session.process(FloatArray(1000), 1000, tick)
                    tick += 1000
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
        val complete =
            events.filterIsInstance<DecoderOutput.Image>().single {
                it.disposition == Disposition.COMPLETE
            }
        assertEquals("Wraase SC2-180", complete.frame.mode)
        assertEquals(256, complete.frame.rows)
        assertTrue(complete.lastTick < tick)
        assertEquals(origin, complete.sourceClock.sourceFirstSample)
    }
}
