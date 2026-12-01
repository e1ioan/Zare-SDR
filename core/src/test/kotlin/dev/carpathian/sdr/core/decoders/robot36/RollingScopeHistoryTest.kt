package dev.carpathian.sdr.core.decoders.robot36

import dev.carpathian.sdr.core.WavPcmReader
import dev.carpathian.sdr.core.decoders.ImageSnapshot
import java.io.File
import kotlin.test.*

class RollingScopeHistoryTest {
    @Test
    fun extendedHistoryWrapsWithoutChangingLatestPixelsOrFrameDecoding() {
        // Keep the former 496-row ring as an independent geometry control, using the same DSP.
        val oldScope = PixelBuffer(640, 992)
        val oldFrame = PixelBuffer(640, 496)
        val old = Decoder(oldScope, oldFrame, "Raw", 16000)
        old.setMode("Robot 36 Color")
        val extended = Recovery("Robot 36 Color")
        val input = FloatArray(2048)
        val a = FloatArray(64)
        val b = FloatArray(64)
        var used = 0
        val file = File(javaClass.getResource("/decoders/robot36-16000.wav")!!.toURI())
        repeat(5) {
            WavPcmReader(file).use { reader ->
                while (reader.positionFrames < reader.info.frames) {
                    val n = reader.read(input)
                    repeat(n) { i ->
                        a[used] = input[i]
                        b[used] = input[i]
                        used++
                        if (used == 64) {
                            old.process(a, 0)
                            extended.process(b)
                            used = 0
                        }
                    }
                }
            }
        }
        old.finishFinite()
        extended.finish()
        val legacyPixels =
            oldScope.pixels.copyOfRange(oldScope.line * 640, (oldScope.line + 496) * 640)
        assertContentEquals(legacyPixels, extended.scope())
        val history = extended.scope(Recovery.HISTORY_ROWS)
        assertEquals(640 * 2048, history.size)
        assertContentEquals(legacyPixels, history.copyOfRange((2048 - 496) * 640, history.size))
        assertTrue(history.asSequence().take((2048 - 496) * 640).distinct().take(101).count() > 100)
        assertEquals(oldFrame.line.coerceAtLeast(0), extended.rows())
        assertContentEquals(
            oldFrame.pixels.copyOf(oldFrame.width * oldFrame.height),
            extended.frame(),
        )
        assertFailsWith<IllegalArgumentException> { extended.scope(2049) }
        assertFailsWith<IllegalArgumentException> { extended.scope(0) }
    }

    @Test
    fun tallScopeFactoryDoesNotWeakenNormalFrameBoundsAndCopiesPixels() {
        assertFailsWith<IllegalArgumentException> {
            ImageSnapshot("frame", 1, 497, 497, IntArray(497))
        }
        val pixels = IntArray(640 * 2048) { it }
        val scope = ImageSnapshot.recoveryScope("Robot36", 2048, pixels)
        pixels[0] = -1
        assertEquals(0, scope.pixel(0, 0))
        assertEquals(2048, scope.height)
        assertEquals(640, scope.width)
        val copy = scope.copyPixels()
        copy[0] = -2
        assertEquals(0, scope.pixel(0, 0))
    }

    @Test
    fun pluginHistoryEndsAtSameNewestRowAndDoesNotChangeCompletedImage() {
        fun decode(
            rows: Int
        ): Pair<
            dev.carpathian.sdr.core.decoders.DecoderOutput.Image,
            dev.carpathian.sdr.core.decoders.DecoderOutput.Image,
        > {
            var scope: dev.carpathian.sdr.core.decoders.DecoderOutput.Image? = null
            var frame: dev.carpathian.sdr.core.decoders.DecoderOutput.Image? = null
            val session =
                dev.carpathian.sdr.core.decoders
                    .SstvDecoder(dev.carpathian.sdr.core.decoders.SstvMode.AUTO, rows)
                    .open {
                        if (it is dev.carpathian.sdr.core.decoders.DecoderOutput.Image) {
                            if (
                                it.kind == dev.carpathian.sdr.core.decoders.ImageKind.RECOVERY_SCOPE
                            )
                                scope = it
                            else if (
                                it.disposition !=
                                    dev.carpathian.sdr.core.decoders.Disposition.PROGRESS
                            )
                                frame = it
                        }
                    }
            val file = File(javaClass.getResource("/decoders/robot36-16000.wav")!!.toURI())
            session.reset(dev.carpathian.sdr.core.decoders.DecoderClock(16000, 16000, 0), "Fixture")
            WavPcmReader(file).use { input ->
                val pcm = FloatArray(2048)
                while (input.positionFrames < input.info.frames) {
                    val first = input.positionFrames
                    val count = input.read(pcm)
                    session.process(pcm, count, first)
                }
            }
            session.endOfInput()
            session.close()
            return checkNotNull(scope) to checkNotNull(frame)
        }
        val (small, smallFrame) = decode(496)
        val (tall, tallFrame) = decode(2048)
        assertEquals(640, tall.frame.width)
        assertEquals(2048, tall.frame.height)
        assertEquals(small.lastTick, tall.lastTick)
        assertContentEquals(
            small.frame.copyPixels(),
            tall.frame.copyPixels().takeLast(640 * 496).toIntArray(),
        )
        assertContentEquals(smallFrame.frame.copyPixels(), tallFrame.frame.copyPixels())
        assertEquals(smallFrame.disposition, tallFrame.disposition)
        assertEquals(240, tallFrame.frame.height)
    }
}
