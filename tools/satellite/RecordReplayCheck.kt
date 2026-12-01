package dev.carpathian.sdr.core.satellite

import dev.carpathian.sdr.core.*
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.math.abs

/** Generated fixture only: never includes private recordings in the handoff. */
fun main(args: Array<String>) {
    val dir = File(args.single())
    val raw = File(dir, "source.cs16")
    check(raw.isFile)
    val samples = raw.length() / 4
    val rate = 2000000
    val center = 145800000L
    val settings = ReceiverSettings(DemodMode.NFM, nfmBandwidthHz = 25000)
    val ended = CountDownLatch(1)
    var ok = false
    var status = ""
    val capture =
        SigMfCapture(
            File(dir, "pass.sigmf"),
            SampleFormat.CS16_LE,
            rate,
            samples,
            8192,
            "Synthetic Doppler",
            "Zare host test",
            settings,
            center,
            83500,
        ) { success, message ->
            ok = success
            status = message
            ended.countDown()
        }
    val pcm = File(dir, "pooled-cs16.f32")
    val wavEnded = CountDownLatch(1)
    var saved: File? = null
    var wavStatus = ""
    val wav =
        WavCapture(
            File(dir, "tracked.wav"),
            finished = { file, message ->
                saved = file
                wavStatus = message
                wavEnded.countDown()
            },
        )
    val producerFailure = AtomicReference<Throwable?>()
    val start = CountDownLatch(1)
    val started = System.nanoTime()
    val wavProducer =
        thread(name = "synthetic-pcm-source") {
            try {
                check(start.await(5, TimeUnit.SECONDS))
                pcm.inputStream().buffered().use { input ->
                    val bytes = ByteArray(4096)
                    val floats = FloatArray(1024)
                    var offeredFrames = 0L
                    while (true) {
                        val n = input.read(bytes)
                        if (n < 0) break
                        check(n % 4 == 0)
                        val frames = n / 4
                        ByteBuffer.wrap(bytes, 0, n)
                            .order(ByteOrder.LITTLE_ENDIAN)
                            .asFloatBuffer()
                            .get(floats, 0, frames)
                        wav.offer(floats, frames)
                        offeredFrames += frames
                        pace(started, offeredFrames, 64000)
                    }
                }
                wav.finish("Synthetic Doppler pass ended")
            } catch (failure: Throwable) {
                producerFailure.set(failure)
                wav.finish("Synthetic producer failed")
            }
        }
    start.countDown()
    raw.inputStream().buffered().use { input ->
        val bytes = ByteArray(8192 * 4)
        var first = 0L
        var tick = -1L
        while (true) {
            val n = input.read(bytes)
            if (n < 0) break
            check(n % 4 == 0)
            if (first * 10 / rate != tick) {
                tick = first * 10 / rate
                capture.boundary("Authorized NCO correction $tick")
            }
            capture.offer(BorrowedIqBlock(bytes, n, SampleFormat.CS16_LE, first), center)
            first += n / 4
            pace(started, first, rate)
            // Real-rate synthetic fixture only; acquisition itself never waits for disk.
        }
        check(first == samples)
    }
    wavProducer.join(20_000)
    check(!wavProducer.isAlive) { "PCM producer did not finish" }
    producerFailure.get()?.let { throw it }
    check(wavEnded.await(20, TimeUnit.SECONDS))
    check(saved != null) { wavStatus }
    check(ended.await(30, TimeUnit.SECONDS))
    check(ok) { status }
    val recording = SigMfArchive.inspect(File(dir, "pass.sigmf")).recording
    check(recording.sampleRate == rate && recording.format == SampleFormat.CS16_LE)
    check(recording.segments.all { it.centerHz == center })
    val replay = SigMfReplaySource(File(dir, "pass.sigmf"))
    var replayed = 0L
    File(dir, "replayed.cs16").outputStream().buffered().use { out ->
        replay.stream(
            replay.replayConfig,
            object : SdrSource.Listener {
                override fun onReady(description: String) {}

                override fun onIq(interleavedU8: ByteArray, count: Int) =
                    error("Native CS16 must not become CU8")

                override fun onBlock(block: BorrowedIqBlock) {
                    check(
                        block.firstComplexSample == replayed && block.format == SampleFormat.CS16_LE
                    )
                    check(block.recordedCenterHz == center)
                    check(block.discontinuity == null)
                    out.write(block.bytes, 0, block.byteCount)
                    replayed += block.complexCount
                }
            },
        )
    }
    replay.close()
    check(replayed == samples)
    fun sha(file: File): List<Byte> {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered().use {
            val buffer = ByteArray(65536)
            while (true) {
                val n = it.read(buffer)
                if (n < 0) break
                digest.update(buffer, 0, n)
            }
        }
        return digest.digest().toList()
    }
    check(sha(raw) == sha(File(dir, "replayed.cs16")))
    var frames = 0L
    var maxError = 0.0
    WavPcmReader(saved!!).use { reader ->
        check(reader.info.sampleRate == 64000)
        pcm.inputStream().buffered().use { reference ->
            val floats = FloatArray(1024)
            val bytes = ByteArray(4096)
            while (true) {
                val n = reader.read(floats)
                if (n == 0) break
                var got = 0
                while (got < n * 4) {
                    val count = reference.read(bytes, got, n * 4 - got)
                    check(count > 0)
                    got += count
                }
                val view =
                    ByteBuffer.wrap(bytes, 0, got).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
                repeat(n) { i ->
                    maxError =
                        maxOf(
                            maxError,
                            abs(floats[i] - view.get().coerceIn(-1f, 32767f / 32768)).toDouble(),
                        )
                }
                frames += n
            }
            check(reference.read() == -1)
        }
    }
    check(frames == pcm.length() / 4)
    check(maxError <= 1.0 / 32768)
    println("PASS simultaneous real-clock SigMF + WAV capture during synthetic Doppler pass")
    println(
        "PASS raw pre-pool SigMF capture/replay: CS16 samples=$samples center=$center rate=$rate byte-exact, no gaps; NCO boundaries ignored"
    )
    println(
        "PASS tracked WAV capture/replay: $frames frames at original 64000 Hz, max quantization error=$maxError"
    )
}

/** Pace only the generated source; recorder offers remain bounded and non-blocking. */
private fun pace(started: Long, samples: Long, rate: Int) {
    val deadline = started + samples * 1_000_000_000L / rate
    while (true) {
        val remaining = deadline - System.nanoTime()
        if (remaining <= 0) return
        java.util.concurrent.locks.LockSupport.parkNanos(minOf(1_000_000L, remaining))
    }
}
