package dev.carpathian.sdr.textpaint

import dev.carpathian.sdr.core.WavPcmReader
import dev.carpathian.sdr.core.spectrogram.NfmTextDetector
import dev.carpathian.sdr.core.textpaint.*
import java.io.File
import kotlin.math.abs
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], manifest = Config.NONE)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SpectrogramDetectorSamplesTest {
    @Test
    fun build247TextSamples() {
        val temp = java.nio.file.Files.createTempDirectory("detect-positive").toFile()
        val root = System.getenv("ZARE_DETECT_WAV")?.let { File(it).apply { mkdirs() } } ?: temp
        try {
            for (style in TextStyle.entries) for (text in
                listOf(
                    "CQ",
                    "W1AW",
                    "G0A",
                    "CT1ABC",
                    "CQ de Zare",
                    "CQ de Zare Porto calling all stations",
                )) {
                val spec = PaintTarget.WAV.preset(style == TextStyle.SCRIPT)
                val plan =
                    PaintPlan(TextRasterizer.render(text, style, spec), PaintTarget.WAV, spec)
                val file = File(root, "${style.name}-${text.replace(' ','_')}.wav")
                PaintedFiles.write(file, plan, 0)
                if (text == "W1AW" && root != temp) {
                    val iq = PaintPlan(plan.pieces.single(), PaintTarget.NFM, spec, 3)
                    for (snr in listOf(null, 12)) PaintedFiles.write(
                        File(root, "${style.name}-W1AW-${snr ?: "clean"}.sigmf"),
                        iq,
                        145500000,
                        snr,
                    )
                }
                var clock = 0L
                var firstTone = -1L
                val starts = mutableListOf<Long>()
                val triggers = mutableListOf<Long>()
                val ends = mutableListOf<Long>()
                val detector =
                    NfmTextDetector(
                        object : NfmTextDetector.Output {
                            override fun sample(value: Float) {
                                if (abs(value) > .001f && firstTone < 0) firstTone = clock
                                clock++
                            }

                            override fun start(onset: Long, detected: Long) {
                                starts.add(onset)
                                triggers.add(detected)
                            }

                            override fun end() {
                                ends.add(clock)
                            }
                        }
                    )
                repeat(3 * 8000) { detector.push8k(0f) }
                WavPcmReader(file).use { wav ->
                    val buffer = FloatArray(1920)
                    while (true) {
                        val count = wav.read(buffer)
                        if (count == 0) break
                        for (i in 0 until count step 6) detector.push8k(buffer[i])
                    }
                }
                val fileEnd = clock
                repeat(2 * 8000) { detector.push8k(0f) }
                val label = file.name
                assertEquals(label, 1, starts.size)
                assertEquals(label, 1, ends.size)
                assertTrue(label, ends.single() >= fileEnd - 6400)
                assertTrue(label, abs(starts.single() - firstTone) < 1200)
                assertTrue(label, triggers.single() - firstTone in 0..6400)
            }
        } finally {
            temp.deleteRecursively()
        }
    }
}
