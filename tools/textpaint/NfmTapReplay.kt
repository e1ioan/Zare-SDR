package dev.carpathian.sdr.tools.textpaint

import dev.carpathian.sdr.Wp1Native
import dev.carpathian.sdr.core.*
import dev.carpathian.sdr.core.spectrogram.NfmTextDetector
import java.io.File
import kotlin.math.roundToInt

/** Replay single-channel CU8 fixtures through the receiver's pooled NFM demodulator. */
fun main(paths: Array<String>) {
    for (path in paths) {
        val file = File(path)
        val archive = SigMfArchive.inspect(file)
        val recording = archive.recording
        require(recording.format == SampleFormat.CU8 && recording.sampleRate == 1_024_000)
        val center = recording.segments.single().centerHz
        val handle =
            Wp1Native.open(
                recording.sampleRate,
                16384,
                center,
                DemodMode.NFM.nativeId,
                0,
                12500,
                false,
                -20f,
            )
        val raw = FloatArray(1024)
        val playback = FloatArray(1024)
        val stamp = LongArray(5)
        val quiet = ByteArray(32768)
        val hits = mutableListOf<Long>()
        var frames = 0L
        var gated = 0L
        var silentOutput = 0L
        val detector =
            NfmTextDetector(
                object : NfmTextDetector.Output {
                    override fun sample(value: Float) {}

                    override fun start(onset: Long, detected: Long) {
                        hits.add(detected)
                    }

                    override fun end() {}
                }
            )
        fun drain() {
            while (true) {
                val n = Wp1Native.readPcm(handle, 0, 0, raw, playback, stamp)
                if (n == 0) return
                check(stamp[1] == frames) { "PCM gap at ${stamp[1]}, expected $frames" }
                frames += n
                if (stamp[4] == 0L) gated += n
                for (i in 0 until n) if (playback[i] == 0f) silentOutput++
                detector.push64k(raw, n)
            }
        }
        try {
            var through = 0L
            SigMfArchive.readBlocks(file, archive) { hz, block ->
                require(block.discontinuity == null && hz == center)
                var at = 0
                while (at < block.complexCount) {
                    val n = minOf(16384, block.complexCount - at)
                    // Reduce amplitude to hold squelch closed while preserving the modulating
                    // tones.
                    for (j in 0 until n * 2) quiet[j] =
                        (((block.bytes[at * 2 + j].toInt() and 255) - 127.5) * .07 + 127.5)
                            .roundToInt()
                            .toByte()
                    check(Wp1Native.push(handle, quiet, n, false, through, center, 0, false))
                    through += n
                    at += n
                    val deadline = System.nanoTime() + 2_000_000_000L
                    while (through / 16 - frames > 1024 && System.nanoTime() < deadline) {
                        drain()
                        if (through / 16 - frames > 1024) Thread.sleep(1)
                    }
                    check(through / 16 - frames <= 1024)
                }
                true
            }
            val deadline = System.nanoTime() + 500_000_000L
            while (frames < through / 16 && System.nanoTime() < deadline) {
                drain()
                Thread.sleep(1)
            }
            check(
                frames >= through / 16 - 16 && gated >= frames * .95 && silentOutput >= frames * .95
            ) {
                "frames=$frames gated=$gated"
            }
            println("${file.name}\tframes=$frames\tclosed=$gated\ttriggers8k=$hits")
            check(hits.size == 1)
        } finally {
            Wp1Native.close(handle)
        }
    }
}
