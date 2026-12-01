package dev.carpathian.sdr.core.decoders

import dev.carpathian.sdr.core.WavPcmReader
import java.io.File
import javax.imageio.ImageIO
import kotlin.math.abs
import kotlin.math.max
import kotlin.test.*

class Pd180Test {
    private fun fixture(name: String = "pd180-44100.wav") =
        File(javaClass.getResource("/decoders/$name")!!.toURI())

    private fun decode(
        chunk: Int = 2048,
        seconds: Int? = null,
        end: String = "EOF",
        name: String = "pd180-44100.wav",
        transform: (Float, Long) -> Float = { v, _ -> v },
    ): List<DecoderOutput> {
        val outputs = mutableListOf<DecoderOutput>()
        val decoder =
            PdSstvDecoder().open { o ->
                if (o is DecoderOutput.Image && o.disposition == Disposition.PROGRESS)
                    outputs.removeAll {
                        it is DecoderOutput.Image && it.disposition == Disposition.PROGRESS
                    }
                outputs.add(o)
            }
        try {
            WavPcmReader(fixture(name)).use { r ->
                decoder.reset(DecoderClock(r.info.sampleRate, 16000, 0), "fixture")
                val converter = PcmRateConverter(r.info.sampleRate, 16000, 0, decoder::process)
                val pcm = FloatArray(2048)
                val limit = seconds?.let { it * r.info.sampleRate.toLong() } ?: r.info.frames
                while (r.positionFrames < limit) {
                    val first = r.positionFrames
                    val n = r.read(pcm, minOf(chunk, (limit - first).coerceAtMost(2048).toInt()))
                    if (n == 0) break
                    repeat(n) { pcm[it] = transform(pcm[it], first + it) }
                    converter.process(pcm, n, first)
                }
                when (end) {
                    "EOF" -> decoder.endOfInput()
                    "GAP" ->
                        decoder.reset(
                            DecoderClock(r.info.sampleRate, 16000, r.positionFrames),
                            "Retuned",
                        )
                    "CANCEL" -> decoder.close()
                }
            }
        } finally {
            decoder.close()
        }
        return outputs
    }

    private fun checkPixels(frame: ImageSnapshot) {
        val expected = ImageIO.read(javaClass.getResource("/decoders/pd120-expected.png"))
        var worst = 0
        for (y in 16 until frame.rows step 31) for (x in 20 until 640 step 40) {
            if (x % 80 !in 12..68 || y % 62 !in 8..54) continue
            for (shift in listOf(0, 8, 16)) worst =
                max(
                    worst,
                    abs(
                        ((frame.pixel(x, y) ushr shift) and 255) -
                            ((expected.getRGB(x, y) ushr shift) and 255)
                    ),
                )
        }
        assertTrue(worst <= 24, "Worst interior PD180 RGB error $worst exceeds 24/255")
    }

    @Test
    fun independentPd180FixtureHasCorrectModeTimingPixelsAndChunkEquality() {
        val outputs = decode()
        assertEquals(
            listOf("PD180"),
            outputs.filterIsInstance<DecoderOutput.Detected>().map { it.mode },
        )
        val complete =
            outputs.filterIsInstance<DecoderOutput.Image>().single {
                it.disposition == Disposition.COMPLETE
            }
        assertEquals("PD180", complete.frame.mode)
        assertEquals(640, complete.frame.width)
        assertEquals(496, complete.frame.rows)
        assertTrue(complete.firstTick in 9700..9820)
        assertTrue(complete.lastTick in 3_007_000..3_008_000)
        assertEquals(44100, complete.sourceClock.sourceRate)
        assertTrue(
            outputs.any {
                it is DecoderOutput.Image &&
                    it.disposition == Disposition.PROGRESS &&
                    it.frame.rows in 8..488
            }
        )
        checkPixels(complete.frame)
        val split =
            decode(137).filterIsInstance<DecoderOutput.Image>().single {
                it.disposition == Disposition.COMPLETE
            }
        assertContentEquals(complete.frame.copyPixels(), split.frame.copyPixels())
    }

    @Test
    fun sameQueuedHostAndWavCallerAutomaticallySelectPd180() {
        var detected = ""
        var complete = 0
        WavDecoderExample.decode(fixture()) { o ->
            when (o) {
                is DecoderOutput.Detected -> detected = o.mode
                is DecoderOutput.Image ->
                    if (o.disposition == Disposition.COMPLETE) {
                        assertEquals("PD180", o.frame.mode)
                        assertEquals(496, o.frame.rows)
                        checkPixels(o.frame)
                        complete++
                    }
                else -> Unit
            }
        }
        assertEquals("PD180", detected)
        assertEquals(1, complete)
    }

    @Test
    fun bothModesAutodetectInOneContinuousSessionAndSwitchBack() {
        val detected = mutableListOf<String>()
        val complete = mutableListOf<String>()
        val s =
            PdSstvDecoder().open { o ->
                if (o is DecoderOutput.Detected) detected.add(o.mode)
                if (o is DecoderOutput.Image && o.disposition == Disposition.COMPLETE) {
                    checkPixels(o.frame)
                    complete.add(o.frame.mode)
                }
            }
        try {
            s.reset(DecoderClock(44100, 16000, 0), "continuous fixture sequence")
            val c = PcmRateConverter(44100, 16000, 0, s::process)
            var first = 0L
            val pcm = FloatArray(2048)
            for (name in
                listOf("pd120-44100.wav", "pd180-44100.wav", "pd120-44100.wav")) WavPcmReader(
                    fixture(name)
                )
                .use { r ->
                    while (true) {
                        val n = r.read(pcm, 997)
                        if (n == 0) break
                        c.process(pcm, n, first)
                        first += n
                    }
                }
            s.endOfInput()
            assertEquals(listOf("PD120", "PD180", "PD120"), detected)
            assertEquals(detected, complete)
        } finally {
            s.close()
        }
    }

    @Test
    fun invalidPd180VisParityDoesNotStartAnImage() {
        val events = decode(chunk = 311, seconds = 2) { v, t -> if (t in 37485L..38808L) 0f else v }
        assertTrue(events.none { it is DecoderOutput.Detected || it is DecoderOutput.Image })
    }

    @Test
    fun pd180EofRetuneAndCancelCannotClaimComplete() {
        for (end in listOf("EOF", "GAP", "CANCEL")) {
            val frames =
                decode(chunk = 701, seconds = 4, end = end).filterIsInstance<DecoderOutput.Image>()
            assertTrue(frames.none { it.disposition == Disposition.COMPLETE })
            val last = frames.last()
            assertEquals("PD180", last.frame.mode)
            assertTrue(last.frame.rows >= 6)
            assertEquals(
                if (end == "CANCEL") Disposition.CANCELLED else Disposition.PARTIAL,
                last.disposition,
            )
            if (end == "GAP") assertEquals("Retuned", last.reason)
        }
    }

    @Test
    fun noisyOffsetPd180HeaderAndPixelsAreRecognizedAcrossSplitBlocks() {
        val events = decode(chunk = 317, name = "pd180-noisy-offset40.wav")
        assertEquals("PD180", events.filterIsInstance<DecoderOutput.Detected>().single().mode)
        val image = events.filterIsInstance<DecoderOutput.Image>().last()
        assertEquals(Disposition.PARTIAL, image.disposition)
        assertTrue(image.frame.rows >= 6)
        val expected = ImageIO.read(javaClass.getResource("/decoders/pd120-expected.png"))
        for (x in 40 until 640 step 80) for (shift in listOf(0, 8, 16)) assertTrue(
            abs(
                ((image.frame.pixel(x, 0) ushr shift) and 255) -
                    ((expected.getRGB(x, 0) ushr shift) and 255)
            ) <= 24
        )
    }
}
