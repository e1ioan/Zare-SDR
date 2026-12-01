package dev.carpathian.sdr.core

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.*
import org.junit.Test

class WavCaptureTest {
    @Test
    fun recordingAndPlaybackShareTheThirtyMinuteLimitAtTheFileRate() {
        assertEquals(172_800_000L, WavFile.maxFramesAt(96_000))
        val file = Files.createTempFile("wav-limit", ".wav").toFile()
        try {
            PcmWavWriter(file, 8_000).use { writer ->
                val oneSecond = ByteArray(16_000)
                repeat(30 * 60) { writer.writePcm16Le(oneSecond, oneSecond.size) }
                assertFailsWith<IllegalArgumentException> { writer.writePcm16Le(oneSecond, 2) }
                writer.finish()
            }
            assertEquals(1_800_000L, WavFile.inspect(file).durationMs)
        } finally {
            file.delete()
        }
    }

    @Test
    fun standardHeaderAndClippingAreExact() {
        val dir = Files.createTempDirectory("zare-wav").toFile()
        try {
            val file = File(dir, "audio.wav")
            PcmWavWriter(file).use { out ->
                out.write(
                    floatArrayOf(
                        -2f,
                        -1f,
                        -0.5f,
                        0f,
                        0.5f,
                        1f,
                        2f,
                        Float.NaN,
                        Float.POSITIVE_INFINITY,
                    ),
                    9,
                )
                out.finish()
            }
            val bytes = file.readBytes()
            val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            assertEquals("RIFF", String(bytes, 0, 4))
            assertEquals(bytes.size - 8, buffer.getInt(4))
            assertEquals("WAVEfmt ", String(bytes, 8, 8))
            assertEquals(16, buffer.getInt(16))
            assertEquals(1, buffer.getShort(20).toInt())
            assertEquals(1, buffer.getShort(22).toInt())
            assertEquals(64000, buffer.getInt(24))
            assertEquals(128000, buffer.getInt(28))
            assertEquals(2, buffer.getShort(32).toInt())
            assertEquals(16, buffer.getShort(34).toInt())
            assertEquals("data", String(bytes, 36, 4))
            assertEquals(18, buffer.getInt(40))
            assertEquals(
                listOf(-32768, -32768, -16384, 0, 16384, 32767, 32767, 0, 0),
                (0..8).map { buffer.getShort(44 + 2 * it).toInt() },
            )
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun producerCopiesBorrowedSamplesAndQueueIsBounded() {
        val queue = PcmQueue(1)
        val pcm = floatArrayOf(0.25f, -0.25f)
        assertTrue(queue.offer(pcm, 2))
        pcm.fill(1f)
        assertFalse(queue.offer(pcm, 2))
        val first = queue.take()!!
        assertEquals(2, first.count)
        assertEquals(0.25f, first.pcm[0])
        assertEquals(-0.25f, first.pcm[1])
        queue.release(first)
        assertTrue(queue.offer(pcm, 1))
        val second = queue.take()!!
        assertEquals(1, second.count)
        assertEquals(1f, second.pcm[0])
        queue.release(second)
        assertTrue(queue.empty)
    }

    @Test
    fun stopDrainsOnlyAcceptedAudioAndAtomicallyPublishes() {
        val dir = Files.createTempDirectory("zare-wav").toFile()
        try {
            val file = File(dir, "audio.wav")
            val done = CountDownLatch(1)
            var result: File? = null
            val capture =
                WavCapture(file) { saved, _ ->
                    result = saved
                    done.countDown()
                }
            repeat(8) { capture.offer(FloatArray(2048) { 0.25f }, 2048) }
            capture.finish()
            capture.offer(FloatArray(2048) { 1f }, 2048)
            assertTrue(done.await(5, TimeUnit.SECONDS))
            assertEquals(file, result)
            val bytes = file.readBytes()
            val b = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            assertEquals(44 + 8 * 2048 * 2, bytes.size)
            assertEquals(bytes.size - 44, b.getInt(40))
            for (i in 44 until bytes.size step 2) assertEquals(8192, b.getShort(i).toInt())
            assertEquals(listOf(file.name), dir.list()!!.toList())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun durationLimitTrimsFinalBlockAndFinishesWithoutStop() {
        val dir = Files.createTempDirectory("zare-wav").toFile()
        try {
            val file = File(dir, "audio.wav")
            val done = CountDownLatch(1)
            var result: File? = null
            val capture =
                WavCapture(file, maxFrames = 2050) { saved, _ ->
                    result = saved
                    done.countDown()
                }
            capture.offer(FloatArray(2048), 2048)
            capture.offer(FloatArray(2048), 2048)
            assertTrue(done.await(5, TimeUnit.SECONDS))
            assertEquals(file, result)
            assertEquals(44 + 2050 * 2L, file.length())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun emptyAndIoFailureDoNotPublishWavOrDamageOlderFiles() {
        val dir = Files.createTempDirectory("zare-wav").toFile()
        try {
            val older = File(dir, "old.wav")
            older.writeText("preserved")
            for (file in listOf(File(dir, "empty.wav"), File(dir, "missing/audio.wav"))) {
                val done = CountDownLatch(1)
                var result: File? = older
                var message = ""
                val capture =
                    WavCapture(file) { saved, text ->
                        result = saved
                        message = text
                        done.countDown()
                    }
                capture.finish()
                assertTrue(done.await(5, TimeUnit.SECONDS))
                assertNull(result)
                assertTrue(message.startsWith("WAV discarded:"))
                assertFalse(file.exists())
                assertFalse(File(file.parentFile, "${file.name}.partial").exists())
            }
            assertEquals("preserved", older.readText())
        } finally {
            dir.deleteRecursively()
        }
    }
}
