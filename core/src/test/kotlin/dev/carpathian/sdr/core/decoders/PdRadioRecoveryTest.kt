package dev.carpathian.sdr.core.decoders

import dev.carpathian.sdr.core.WavPcmReader
import java.io.File
import javax.imageio.ImageIO
import kotlin.math.abs
import kotlin.test.*

class PdRadioRecoveryTest {
    private data class Result(
        val events: MutableList<DecoderOutput> = mutableListOf(),
        val scopes: MutableList<DecoderOutput.Image> = mutableListOf(),
    )

    private fun decode(mode: Int, selected: SstvMode, chunk: Int = 701): Result {
        val r = Result()
        val session =
            SstvDecoder(selected).open { event ->
                if (event is DecoderOutput.Image && event.kind == ImageKind.RECOVERY_SCOPE) {
                    // Retain selected checkpoints, not every full-color scope allocation.
                    if (
                        event.lastTick > 6 * 16000 &&
                            r.scopes.none { it.lastTick / 32000 == event.lastTick / 32000 }
                    )
                        r.scopes.add(event)
                } else if (
                    event !is DecoderOutput.Image || event.disposition != Disposition.PROGRESS
                )
                    r.events.add(event)
            }
        WavPcmReader(File(javaClass.getResource("/decoders/pd$mode-radio-sim-16000.wav")!!.toURI()))
            .use { w ->
                session.reset(DecoderClock(16000, 16000, 0), "Radio channel simulation")
                val b = FloatArray(2048)
                while (true) {
                    val first = w.positionFrames
                    val n = w.read(b, chunk)
                    if (n == 0) break
                    session.process(b, n, first)
                }
                session.endOfInput()
                session.close()
            }
        return r
    }

    private fun matchingRows(frame: ImageSnapshot): Int {
        val expected = ImageIO.read(javaClass.getResource("/decoders/pd120-expected.png"))
        return (0 until 496).count { y ->
            (0 until 8).any { band ->
                (0 until 8).sumOf { col ->
                    val a = frame.pixel(40 + col * 80, y)
                    val b = expected.getRGB(40 + col * 80, band * 62)
                    listOf(0, 8, 16).sumOf { shift ->
                        abs((a ushr shift and 255) - (b ushr shift and 255))
                    }
                } < 8 * 3 * 45
            }
        }
    }

    @Test
    fun autoAcquiresPdWithErasedSyncJitterClippingNoiseAndNoHeader() {
        for (mode in listOf(120, 180)) {
            val r = decode(mode, SstvMode.AUTO)
            assertTrue(
                r.events.any { it is DecoderOutput.Detected && it.mode == "PD$mode" },
                "No auto PD$mode acquisition",
            )
            assertTrue(
                r.scopes.any { it.lastTick > 16 * 16000 && it.frame.mode == "PD$mode" },
                "Recovery stopped after fade",
            )
            val matches = r.scopes.map { matchingRows(it.frame) }
            println("PD$mode auto recovered-pattern rows: $matches")
            assertTrue(matches.last() >= 16, "PD$mode recovered content: $matches")
            assertTrue(
                r.events.none {
                    it is DecoderOutput.Image && it.disposition == Disposition.COMPLETE
                }
            )
        }
    }

    @Test
    fun manualPdFindsPhaseWithoutWaitingForConsecutiveGoodSyncs() {
        for ((mode, selected) in listOf(120 to SstvMode.PD120, 180 to SstvMode.PD180)) {
            val r = decode(mode, selected)
            assertTrue(r.scopes.first().frame.mode == "PD$mode")
            val matches = r.scopes.map { matchingRows(it.frame) }
            println("PD$mode manual recovered-pattern rows: $matches")
            assertTrue(matches.last() >= 20, "PD$mode manual phase/content: $matches")
        }
    }

    @Test
    fun pdRadioRecoveryIsChunkIndependent() {
        for (mode in listOf(120, 180)) {
            val a = decode(mode, SstvMode.AUTO, 137).scopes.last().frame
            val b = decode(mode, SstvMode.AUTO, 2048).scopes.last().frame
            assertContentEquals(a.copyPixels(), b.copyPixels())
        }
    }
}
