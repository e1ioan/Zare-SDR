package dev.carpathian.sdr.core

import java.io.*
import java.nio.ByteBuffer
import java.nio.file.Files
import kotlin.test.*
import org.junit.Test

class IqDurationTest {
    private fun metadata(rate: Int, seconds: Int, v2: Boolean) =
        IqMetadata(
            RadioConfig(91_500_000, rate, 12),
            123,
            rate.toLong() * seconds,
            true,
            if (v2) ReceiverSettings() else null,
        )

    private fun header(info: IqMetadata) =
        ByteArrayOutputStream()
            .also { ReferenceIq.writeHeader(DataOutputStream(it), info) }
            .toByteArray()

    /** Large synthetic input without allocating a recording-sized buffer. */
    private class Zeros(var remaining: Long) : InputStream() {
        override fun read(): Int = if (remaining-- > 0) 0 else -1

        override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
            if (remaining <= 0) return -1
            val count = minOf(remaining, length.toLong()).toInt()
            bytes.fill(0, offset, offset + count)
            remaining -= count
            return count
        }
    }

    private class Counter : OutputStream() {
        var count = 0L
        var largestWrite = 0

        override fun write(value: Int) {
            count++
        }

        override fun write(bytes: ByteArray, offset: Int, length: Int) {
            count += length
            largestWrite = maxOf(largestWrite, length)
        }
    }

    @Test
    fun fifteenSecondCaptureWritesExactPayloadWithoutGrowingTheQueue() {
        val dir = Files.createTempDirectory("iq-capture-duration").toFile()
        try {
            val info = metadata(1_024_000, 15, true)
            val file = File(dir, "capture.asdriq")
            val done = java.util.concurrent.CountDownLatch(1)
            var success = false
            var message = ""
            val capture =
                ReferenceCapture(file, info) { ok, result ->
                    success = ok
                    message = result
                    done.countDown()
                }
            val block = ByteArray(32768) { 90 }
            var offered = 0L
            while (offered < info.samples * 2 && done.count > 0) {
                capture.offer(block, block.size)
                offered += block.size
                Thread.sleep(2)
            }
            assertTrue(done.await(5, java.util.concurrent.TimeUnit.SECONDS))
            assertTrue(success, message)
            assertEquals(info, ReferenceIq.inspect(file))
            DataInputStream(file.inputStream().buffered()).use { input ->
                assertEquals(info, ReferenceIq.readHeader(input))
                var samples = 0L
                while (true) {
                    val count = input.read(block)
                    if (count < 0) break
                    assertTrue((0 until count).all { block[it] == 90.toByte() })
                    samples += count
                }
                assertEquals(info.samples * 2, samples)
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun importsAllDurationsAtBothRatesAndVersionsWithBoundedWrites() {
        assertEquals(30, ReferenceIq.DEFAULT_DURATION_SECONDS)
        assertEquals(listOf(5, 15, 30, 60), ReferenceIq.CAPTURE_DURATIONS)
        for (rate in listOf(1_024_000, 2_048_000)) {
            for (seconds in ReferenceIq.CAPTURE_DURATIONS) {
                for (v2 in listOf(false, true)) {
                    val info = metadata(rate, seconds, v2)
                    val input =
                        SequenceInputStream(
                            ByteArrayInputStream(header(info)),
                            Zeros(info.samples * 2),
                        )
                    val output = Counter()
                    assertEquals(info, ReferenceIq.copyClip(input, output))
                    assertEquals(info.headerBytes + info.samples * 2, output.count)
                    assertTrue(output.largestWrite <= 32768)
                }
            }
        }
    }

    @Test
    fun sixtySecondClipsInspectAndReplayWithOriginalClockAndSettings() {
        val dir = Files.createTempDirectory("iq-duration").toFile()
        try {
            for (rate in listOf(1_024_000, 2_048_000)) {
                for (v2 in listOf(false, true)) {
                    val info = metadata(rate, 60, v2)
                    val file = File(dir, "clip.asdriq")
                    RandomAccessFile(file, "rw").use {
                        it.setLength(0)
                        it.write(header(info))
                        it.setLength(info.headerBytes + info.samples * 2)
                    }
                    assertEquals(info, ReferenceIq.inspect(file))
                    val source = ReplaySource(file)
                    var blocks = 0
                    source.stream(
                        info.config,
                        object : SdrSource.Listener {
                            override fun onReady(description: String) = Unit

                            override fun onIq(interleavedU8: ByteArray, count: Int) =
                                error("Use original block clock")

                            override fun onBlock(block: BorrowedIqBlock) {
                                assertEquals(0L, block.firstComplexSample)
                                blocks++
                                source.close()
                            }
                        },
                    )
                    assertEquals(1, blocks)
                }
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun rejectsOverlongHeadersBeforeWritingAndRejectsTruncationAndTrailingData() {
        val info = metadata(1_024_000, 60, true)
        val bad = header(info)
        ByteBuffer.wrap(bad).putLong(32, info.samples + 1)
        val output = Counter()
        assertFailsWith<IllegalArgumentException> {
            ReferenceIq.copyClip(ByteArrayInputStream(bad), output)
        }
        assertEquals(0L, output.count)
        val small = info.copy(samples = 4)
        assertFailsWith<EOFException> {
            ReferenceIq.copyClip(ByteArrayInputStream(header(small) + ByteArray(7)), Counter())
        }
        assertFailsWith<IllegalArgumentException> {
            ReferenceIq.copyClip(ByteArrayInputStream(header(small) + ByteArray(9)), Counter())
        }
    }
}
