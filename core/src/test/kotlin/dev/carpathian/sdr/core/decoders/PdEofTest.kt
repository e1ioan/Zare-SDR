package dev.carpathian.sdr.core.decoders

import dev.carpathian.sdr.core.WavPcmReader
import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files
import javax.imageio.ImageIO
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.sin
import kotlin.test.*

class PdEofTest {
    private fun fixture(mode: String) =
        File(javaClass.getResource("/decoders/${mode.lowercase()}-44100.wav")!!.toURI())

    private fun decode(
        mode: String,
        chunk: Int = 2048,
        cutFrames: Int = 0,
        endKind: String = "EOF",
    ): DecoderOutput.Image {
        var last: DecoderOutput.Image? = null
        var complete = 0
        val session =
            PdSstvDecoder().open {
                if (it is DecoderOutput.Image) {
                    last = it
                    if (it.disposition == Disposition.COMPLETE) complete++
                }
            }
        try {
            WavPcmReader(fixture(mode)).use { r ->
                session.reset(DecoderClock(r.info.sampleRate, 16000, 0), "exact EOF")
                val converter = PcmRateConverter(r.info.sampleRate, 16000, 0, session::process)
                val pcm = FloatArray(2048)
                val end =
                    r.info.frames - r.info.sampleRate / 5 - cutFrames // remove artificial200ms tail
                while (r.positionFrames < end) {
                    val first = r.positionFrames
                    val n =
                        r.read(
                            pcm,
                            minOf(chunk, (end - first).coerceAtMost(chunk.toLong()).toInt()),
                        )
                    converter.process(pcm, n, first)
                }
                when (endKind) {
                    "EOF" -> {
                        converter.finish()
                        session.endOfInput()
                        converter.finish()
                        session.endOfInput()
                    }
                    "CANCEL" -> session.close()
                    "GAP" -> session.reset(DecoderClock(r.info.sampleRate, 16000, end), "Seek")
                }
                assertTrue(
                    last!!.lastTick.toDouble() * r.info.sampleRate / 16000 < end.toDouble(),
                    "Image clock passed actual source EOF",
                )
                assertTrue(complete <= 1, "EOF finalization emitted duplicate completion")
            }
            return last!!
        } finally {
            session.close()
        }
    }

    private fun verifyLastRows(image: DecoderOutput.Image) {
        assertEquals(496, image.frame.rows)
        assertEquals(Disposition.COMPLETE, image.disposition)
        val expected = ImageIO.read(javaClass.getResource("/decoders/pd120-expected.png"))
        for (y in 494..495) for (x in 20 until 640 step 40) for (shift in
            listOf(0, 8, 16)) assertTrue(
            abs(
                ((image.frame.pixel(x, y) ushr shift) and 255) -
                    ((expected.getRGB(x, y) ushr shift) and 255)
            ) <= 24,
            "${image.frame.mode} last-row pixel ($x,$y) channel$shift differs",
        )
    }

    @Test
    fun pd120CompletesWithoutAppendedSilence() {
        verifyLastRows(decode("PD120"))
    }

    @Test
    fun pd180CompletesWithoutAppendedSilence() {
        verifyLastRows(decode("PD180"))
    }

    @Test
    fun finiteEndPixelsAreIndependentOfBlockSizeForBothModes() {
        for (mode in listOf("PD120", "PD180")) assertContentEquals(
            decode(mode).frame.copyPixels(),
            decode(mode, 137).frame.copyPixels(),
        )
    }

    @Test
    fun missingPictureDataStillRemainsPartialEvenInsideFilterLookahead() {
        for (mode in listOf("PD120", "PD180")) for (cut in listOf(44, 441, 14700)) {
            val image = decode(mode, 311, cut)
            assertEquals(Disposition.PARTIAL, image.disposition, "$mode cut$cut source frames")
            assertEquals(494, image.frame.rows)
        }
    }

    @Test
    fun cancelAndSeekDoNotRunNaturalEofFinalization() {
        for (mode in listOf("PD120", "PD180")) for (end in listOf("CANCEL", "GAP")) {
            val image = decode(mode, endKind = end)
            assertEquals(
                if (end == "CANCEL") Disposition.CANCELLED else Disposition.PARTIAL,
                image.disposition,
            )
            assertEquals(494, image.frame.rows)
        }
    }

    @Test
    fun queuedWavHostFinishesRealUnpaddedFilesAndRejectsTruncatedOnes() {
        for (mode in listOf("PD120", "PD180")) for (cut in listOf(0, 44)) {
            val path = Files.createTempFile("sstv-exact-end-", ".wav")
            try {
                Files.copy(
                    fixture(mode).toPath(),
                    path,
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                )
                val info = WavPcmReader(path.toFile()).use { it.info }
                require(
                    info.dataOffset == 44L && info.channels == 1
                ) // known independent encoder fixture format
                val frames = info.frames - info.sampleRate / 5 - cut
                val dataBytes = frames * 2
                RandomAccessFile(path.toFile(), "rw").use { f ->
                    f.setLength(44 + dataBytes)
                    fun le32(at: Long, value: Long) {
                        f.seek(at)
                        repeat(4) { f.write((value ushr (it * 8)).toInt()) }
                    }
                    le32(4, 36 + dataBytes)
                    le32(40, dataBytes)
                }
                var last: DecoderOutput.Image? = null
                WavDecoderExample.decode(path.toFile()) { if (it is DecoderOutput.Image) last = it }
                if (cut == 0) verifyLastRows(last!!)
                else {
                    assertEquals(Disposition.PARTIAL, last!!.disposition)
                    assertEquals(494, last!!.frame.rows)
                }
                assertTrue(last!!.lastTick.toDouble() * info.sampleRate / 16000 < frames.toDouble())
            } finally {
                Files.deleteIfExists(path)
            }
        }
    }

    @Test
    fun converterFinishUsesOnlyActualClockRangeAndIsIdempotent() {
        for (rate in listOf(8000, 16000, 44100, 64000, 96000)) for (size in listOf(37, 4096)) {
            val first = 12345L
            val ticks = mutableListOf<Long>()
            val values = mutableListOf<Float>()
            val converter =
                PcmRateConverter(rate, 16000, first) { p, n, index ->
                    repeat(n) {
                        ticks.add(index + it)
                        values.add(p[it])
                    }
                }
            var done = 0
            while (done < size) {
                val n = minOf(31, size - done)
                val pcm = FloatArray(n) { sin(2 * PI * 1900 * (done + it) / rate).toFloat() }
                converter.process(pcm, n, first + done)
                done += n
            }
            converter.finish()
            val expected =
                (ceil((first + size).toDouble() * 16000 / rate) -
                        ceil(first.toDouble() * 16000 / rate))
                    .toInt()
            assertEquals(expected, ticks.size)
            assertTrue(ticks.zipWithNext().all { it.second == it.first + 1 })
            assertTrue(
                ticks.all {
                    it.toDouble() * rate / 16000 >= first &&
                        it.toDouble() * rate / 16000 < first + size
                }
            )
            assertTrue(values.all { it.isFinite() })
            converter.finish()
            assertEquals(expected, ticks.size)
            assertFailsWith<IllegalStateException> {
                converter.process(FloatArray(1), 1, first + size)
            }
        }
    }

    @Test
    fun exactFixed16kInputAlsoCompletesWithoutAnExtraClockTick() {
        for (mode in listOf("PD120", "PD180")) {
            var last: DecoderOutput.Image? = null
            val s = PdSstvDecoder().open { if (it is DecoderOutput.Image) last = it }
            try {
                WavPcmReader(fixture(mode)).use { r ->
                    val endSource = r.info.frames - r.info.sampleRate / 5
                    val end16 =
                        endSource * 16000 / r.info.sampleRate // finite integer-frame16k source
                    s.reset(DecoderClock(16000, 16000, 0), "fixed16k EOF")
                    val converter =
                        PcmRateConverter(r.info.sampleRate, 16000, 0) { p, n, first ->
                            val count = minOf(n.toLong(), end16 - first).coerceAtLeast(0).toInt()
                            if (count > 0) s.process(p, count, first)
                        }
                    val pcm = FloatArray(2048)
                    while (r.positionFrames < endSource) {
                        val first = r.positionFrames
                        val count = r.read(pcm, minOf(2048L, endSource - first).toInt())
                        converter.process(pcm, count, first)
                    }
                    converter.finish()
                    s.endOfInput()
                    verifyLastRows(last!!)
                    assertEquals(16000, last!!.sourceClock.sourceRate)
                    assertTrue(last!!.lastTick < end16)
                }
            } finally {
                s.close()
            }
        }
    }
}
