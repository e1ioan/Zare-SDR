package dev.carpathian.sdr.core

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.math.roundToInt
import kotlin.test.*
import org.junit.Test

class SstvWavRecordingTest {
    private fun directory() = Files.createTempDirectory("sstv-wav-test").toFile()

    private fun samples(first: Long, count: Int) =
        FloatArray(count) { ((first + it) % 10000).toFloat() / 20000 }

    private fun feed(
        r: SstvWavRecording,
        first: Long,
        count: Int,
        rate: Int = 64000,
        token: Long = 1,
    ) {
        var at = 0
        while (at < count) {
            val n = minOf(2048, count - at)
            r.offer(token, samples(first + at, n), n, first + at, rate)
            assertTrue(r.awaitIdle())
            at += n
        }
    }

    private fun wav(dir: File) =
        dir.listFiles()!!.filter { it.extension == "wav" }.single().readBytes()

    private fun le(b: ByteArray, offset: Int) =
        ByteBuffer.wrap(b, offset, 4).order(ByteOrder.LITTLE_ENDIAN).int

    private fun sample(b: ByteArray, i: Int) =
        ByteBuffer.wrap(b, 44 + i * 2, 2).order(ByteOrder.LITTLE_ENDIAN).short.toInt()

    @Test
    fun delayedDetectionIncludesExactlyOneSecondBeforeSignalWithNoDuplication() {
        val dir = directory()
        val states = CopyOnWriteArrayList<SstvWavRecording.State>()
        val r = SstvWavRecording(dir, states::add)
        try {
            r.begin(1)
            r.setAuto(true)
            feed(r, 0, 192000) // Detector notification arrives one second after signal onset.
            r.detected(1, 128000)
            assertTrue(r.awaitIdle())
            feed(r, 192000, 32000)
            r.frameEnded(1)
            assertTrue(r.awaitIdle())
            val b = wav(dir)
            assertEquals(64000, le(b, 24))
            assertEquals(160000 * 2, le(b, 40))
            for (i in 0 until 160000) assertEquals(
                (samples(64000L + i, 1)[0] * 32768).roundToInt(),
                sample(b, i),
            )
            assertEquals(1000L, states.first { it.recording }.preRollMillis)
        } finally {
            r.close()
            assertTrue(r.awaitClosed())
            dir.deleteRecursively()
        }
    }

    @Test
    fun startupPreRollIsHonestAndOriginalWavRateIsPreserved() {
        val dir = directory()
        val states = CopyOnWriteArrayList<SstvWavRecording.State>()
        val r = SstvWavRecording(dir, states::add)
        try {
            r.begin(1)
            r.setAuto(true)
            feed(r, 480000, 24000, 48000)
            r.detected(1, 492000)
            assertTrue(r.awaitIdle())
            r.end(1)
            assertTrue(r.awaitIdle())
            assertEquals(48000, le(wav(dir), 24))
            assertEquals(48000, le(wav(dir), 40))
            assertEquals(250L, states.first { it.recording }.preRollMillis)
        } finally {
            r.close()
            r.awaitClosed()
            dir.deleteRecursively()
        }
    }

    @Test
    fun manualRecordingHasNoPreRollAndDoesNotStopOnFrameEnd() {
        val dir = directory()
        val r = SstvWavRecording(dir)
        try {
            r.begin(1)
            feed(r, 0, 4000)
            r.startManual()
            assertTrue(r.awaitIdle())
            feed(r, 4000, 5000)
            r.frameEnded(1)
            assertTrue(r.awaitIdle())
            feed(r, 9000, 3000)
            r.stop()
            assertTrue(r.awaitIdle())
            assertEquals(16000, le(wav(dir), 40))
        } finally {
            r.close()
            r.awaitClosed()
            dir.deleteRecursively()
        }
    }

    @Test
    fun sourceBoundaryRejectsOldDetectionAndNeverJoinsOldHistory() {
        val dir = directory()
        val r = SstvWavRecording(dir)
        try {
            r.begin(1)
            r.setAuto(true)
            feed(r, 0, 64000)
            val old = r.ticket()
            r.boundary(1, "Retuned")
            r.detected(1, 50000, old)
            assertTrue(r.awaitIdle())
            assertTrue(dir.listFiles().orEmpty().isEmpty())
            feed(r, 64000, 32000)
            r.detected(1, 80000)
            assertTrue(r.awaitIdle())
            r.end(1)
            assertTrue(r.awaitIdle())
            assertEquals(64000, le(wav(dir), 40))
        } finally {
            r.close()
            r.awaitClosed()
            dir.deleteRecursively()
        }
    }

    @Test
    fun autoOffAndStartGateProduceNoFiles() {
        val dir = directory()
        val r = SstvWavRecording(dir, canStart = { false })
        try {
            r.begin(1)
            feed(r, 0, 64000)
            r.detected(1, 32000)
            r.startManual()
            assertTrue(r.awaitIdle())
            r.setAuto(true)
            r.detected(1, 32000)
            assertTrue(r.awaitIdle())
            assertTrue(dir.listFiles().orEmpty().isEmpty())
        } finally {
            r.close()
            r.awaitClosed()
            dir.deleteRecursively()
        }
    }

    @Test
    fun boundedQueueOverflowDiscardsFileWithoutBlockingProducer() {
        val dir = directory()
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val states = CopyOnWriteArrayList<SstvWavRecording.State>()
        val r =
            SstvWavRecording(
                dir,
                states::add,
                canStart = {
                    entered.countDown()
                    release.await()
                    true
                },
            )
        try {
            r.begin(1)
            feed(r, 0, 2048)
            r.startManual()
            assertTrue(entered.await(5, java.util.concurrent.TimeUnit.SECONDS))
            repeat(100) { r.offer(1, FloatArray(2048), 2048, 2048L * (it + 1), 64000) }
            release.countDown()
            val deadline = System.nanoTime() + 5_000_000_000
            while (states.none { "overflow" in it.message } && System.nanoTime() < deadline) Thread
                .sleep(5)
            assertTrue(states.any { "overflow" in it.message })
            assertTrue(r.awaitIdle())
            assertTrue(
                dir.listFiles().orEmpty().none {
                    it.extension == "wav" || it.extension == "partial"
                }
            )
        } finally {
            release.countDown()
            r.close()
            r.awaitClosed()
            dir.deleteRecursively()
        }
    }
}
