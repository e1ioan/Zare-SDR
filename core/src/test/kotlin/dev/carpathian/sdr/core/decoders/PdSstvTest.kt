package dev.carpathian.sdr.core.decoders

import dev.carpathian.sdr.core.WavPcmReader
import java.io.File
import javax.imageio.ImageIO
import kotlin.math.*
import kotlin.random.Random
import kotlin.test.*

class PdSstvTest {
    private fun fixture() = File(javaClass.getResource("/decoders/pd120-44100.wav")!!.toURI())

    private fun decode(
        chunk: Int,
        stop: Long = Long.MAX_VALUE,
        transform: (Float, Long) -> Float = { v, _ -> v },
    ): List<DecoderOutput> {
        val outputs = mutableListOf<DecoderOutput>()
        // Keep only final/progress counts during testing rather than retaining every frame.
        val decoder =
            PdSstvDecoder().open { o ->
                if (o is DecoderOutput.Image && o.disposition == Disposition.PROGRESS) {
                    outputs.removeAll {
                        it is DecoderOutput.Image && it.disposition == Disposition.PROGRESS
                    }
                }
                outputs.add(o)
            }
        WavPcmReader(fixture()).use { reader ->
            decoder.reset(DecoderClock(reader.info.sampleRate, 16000, 0), "Fixture")
            val converter = PcmRateConverter(reader.info.sampleRate, 16000, 0, decoder::process)
            val pcm = FloatArray(2048)
            while (reader.positionFrames < stop) {
                val first = reader.positionFrames
                val n = reader.read(pcm, minOf(chunk, (stop - first).coerceAtMost(2048).toInt()))
                if (n == 0) break
                repeat(n) { pcm[it] = transform(pcm[it], first + it) }
                converter.process(pcm, n, first)
            }
        }
        decoder.endOfInput()
        decoder.close()
        return outputs
    }

    @Test
    fun independentPysstv44100FixtureDecodesValidatedColorPixels() {
        val outputs = decode(2048)
        val images = outputs.filterIsInstance<DecoderOutput.Image>()
        assertTrue(
            outputs.any { it is DecoderOutput.Detected && it.mode == "PD120" },
            outputs.toString(),
        )
        val frame = images.single { it.disposition == Disposition.COMPLETE }.frame
        assertEquals(496, frame.rows)
        val expected = ImageIO.read(javaClass.getResource("/decoders/pd120-expected.png"))
        var worst = 0
        for (y in 16 until 496 step 31) for (x in 20 until 640 step 40) {
            // Compare interiors only: finite audio bandwidth spreads sharp edges.
            if (x % 80 !in 12..68 || y % 62 !in 8..54) continue
            val actual = frame.pixel(x, y)
            val reference = expected.getRGB(x, y)
            for (shift in listOf(0, 8, 16)) worst =
                max(worst, abs(((actual ushr shift) and 255) - ((reference ushr shift) and 255)))
        }
        assertTrue(worst <= 24, "Worst interior RGB error $worst exceeds 24/255")
        assertTrue(images.any { it.disposition == Disposition.PROGRESS && it.frame.rows in 8..488 })
        assertTrue(
            images.single { it.disposition == Disposition.COMPLETE }.lastTick in
                2_020_000..2_040_000
        )
        val copy = frame.copyPixels()
        copy.fill(0)
        assertNotEquals(0, frame.pixel(20, 20))
    }

    @Test
    fun stationIdentificationBeforeLeaderDoesNotHideValidatedPdFrame() {
        fun decodePrefixed(chunk: Int): List<DecoderOutput> {
            val events = mutableListOf<DecoderOutput>()
            val session =
                SstvDecoder().open { event ->
                    if (
                        event !is DecoderOutput.Image ||
                            event.kind == ImageKind.FRAME &&
                                event.disposition != Disposition.PROGRESS
                    )
                        events.add(event)
                }
            session.reset(DecoderClock(44100, 16000, 0), "prefixed fixture")
            val converter = PcmRateConverter(44100, 16000, 0, session::process)
            // Station identification includes 1900 Hz separated from the VIS leader by
            // sustained off-header tones. Those tones must end the earlier 1900 Hz run.
            val prefix =
                FloatArray(17640) { i ->
                    val hz =
                        when {
                            i < 4410 -> 1900
                            i < 13230 -> 1500
                            else -> 2300
                        }
                    (0.5 * sin(2 * PI * hz * i / 44100)).toFloat()
                }
            var offset = 0
            while (offset < prefix.size) {
                val n = minOf(chunk, prefix.size - offset)
                converter.process(prefix.copyOfRange(offset, offset + n), n, offset.toLong())
                offset += n
            }
            WavPcmReader(fixture()).use { reader ->
                val pcm = FloatArray(chunk)
                while (true) {
                    val first = reader.positionFrames + prefix.size
                    val n = reader.read(pcm)
                    if (n == 0) break
                    converter.process(pcm, n, first)
                }
            }
            converter.finish()
            session.endOfInput()
            session.endOfInput()
            session.close()
            return events
        }
        val large = decodePrefixed(2048)
        val split = decodePrefixed(137)
        fun image(events: List<DecoderOutput>) =
            events.filterIsInstance<DecoderOutput.Image>().single {
                it.disposition == Disposition.COMPLETE
            }
        assertEquals(
            listOf("PD120"),
            large.filterIsInstance<DecoderOutput.Detected>().map { it.mode },
        )
        assertEquals(496, image(large).frame.rows)
        assertEquals("All line pairs synchronized", image(large).reason)
        assertEquals(image(large).firstTick, image(split).firstTick)
        assertEquals(image(large).lastTick, image(split).lastTick)
        assertContentEquals(image(large).frame.copyPixels(), image(split).frame.copyPixels())
    }

    @Test
    fun splitBlocksMatchContinuousClockExactly() {
        fun final(chunk: Int) =
            decode(chunk)
                .filterIsInstance<DecoderOutput.Image>()
                .single { it.disposition == Disposition.COMPLETE }
                .frame
                .copyPixels()
        assertContentEquals(final(2048), final(137))
    }

    @Test
    fun noiseAndInvalidVisDoNotOpenImage() {
        val events = mutableListOf<DecoderOutput>()
        val s = PdSstvDecoder().open(events::add)
        s.reset(DecoderClock(16000, 16000, 0), "Test")
        val random = Random(192)
        repeat(200) { n ->
            s.process(FloatArray(997) { random.nextFloat() * 0.1f - 0.05f }, 997, n * 997L)
        }
        assertTrue(events.none { it is DecoderOutput.Detected })
        s.close()
        // Replace the 30 ms parity bit in independently generated audio with silence.
        val corrupted =
            decode(311, 44100 * 2L) { v, t ->
                if (t in (44100 * 0.85).toLong()..(44100 * 0.88).toLong()) 0f else v
            }
        assertTrue(corrupted.none { it is DecoderOutput.Detected })
    }

    @Test
    fun truncationAndLostSyncArePartialNeverComplete() {
        val truncated = decode(701, 44100 * 3L).filterIsInstance<DecoderOutput.Image>()
        assertTrue(truncated.any { it.disposition == Disposition.PARTIAL && it.frame.rows > 0 })
        assertTrue(truncated.none { it.disposition == Disposition.COMPLETE })
        val lost =
            decode(2048, 44100 * 4L) { v, t -> if (t > 44100 * 2) 0f else v }
                .filterIsInstance<DecoderOutput.Image>()
        assertTrue(lost.any { it.disposition == Disposition.PARTIAL })
        assertTrue(lost.none { it.disposition == Disposition.COMPLETE })
    }

    @Test
    fun resetAndCancelHaveExplicitDisposition() {
        val events = mutableListOf<DecoderOutput>()
        val s = PdSstvDecoder().open(events::add)
        WavPcmReader(fixture()).use { r ->
            val c = PcmRateConverter(44100, 16000, 0, s::process)
            val b = FloatArray(2048)
            s.reset(DecoderClock(44100, 16000, 0), "start")
            while (r.positionFrames < 44100 * 3) {
                val first = r.positionFrames
                val n = r.read(b)
                c.process(b, n, first)
            }
            s.reset(DecoderClock(44100, 16000, r.positionFrames), "Retuned")
        }
        assertTrue(
            events.any {
                it is DecoderOutput.Image &&
                    it.disposition == Disposition.PARTIAL &&
                    it.reason == "Retuned"
            }
        )
        s.close()
    }

    @Test
    fun noiseOffsetAndUncertainStartRetainValidPixels() {
        val events = mutableListOf<DecoderOutput>()
        val s =
            PdSstvDecoder().open { o ->
                if (o is DecoderOutput.Image) events.removeAll { it is DecoderOutput.Image }
                events.add(o)
            }
        val file = File(javaClass.getResource("/decoders/pd120-noisy-offset40.wav")!!.toURI())
        WavPcmReader(file).use { r ->
            s.reset(DecoderClock(44100, 16000, 0), "noisy offset fixture")
            val c = PcmRateConverter(44100, 16000, 0, s::process)
            val pcm = FloatArray(2048)
            while (true) {
                val first = r.positionFrames
                val n = r.read(pcm, 317)
                if (n == 0) break
                c.process(pcm, n, first)
            }
        }
        s.close()
        assertTrue(events.any { it is DecoderOutput.Detected })
        val image = events.filterIsInstance<DecoderOutput.Image>().last()
        assertTrue(image.disposition != Disposition.COMPLETE)
        assertTrue(image.frame.rows >= 6)
        val expected = ImageIO.read(javaClass.getResource("/decoders/pd120-expected.png"))
        var worst = 0
        for (x in 40 until 640 step 80) for (shift in listOf(0, 8, 16)) worst =
            max(
                worst,
                abs(
                    ((image.frame.pixel(x, 0) ushr shift) and 255) -
                        ((expected.getRGB(x, 0) ushr shift) and 255)
                ),
            )
        assertTrue(worst <= 24, "Noisy interior RGB error $worst")
    }

    @Test
    fun callerFedHostDecodesFullWavWithoutUsbAndWithoutDropping() {
        var complete = 0
        WavDecoderExample.decode(fixture()) { o ->
            if (o is DecoderOutput.Image && o.disposition == Disposition.COMPLETE) {
                assertEquals(496, o.frame.rows)
                assertEquals(44100, o.sourceClock.sourceRate)
                complete++
            }
        }
        assertEquals(1, complete)
    }
}
