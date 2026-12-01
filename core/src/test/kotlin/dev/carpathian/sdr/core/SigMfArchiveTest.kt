package dev.carpathian.sdr.core

import java.io.File
import java.io.OutputStream
import java.io.RandomAccessFile
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.*

class SigMfArchiveTest {
    @Test
    fun fullMinuteAtWideRatesWritesAndReopensAtTheOriginalClock() {
        val center = 1_090_000_000L
        for (format in listOf(SampleFormat.CS16_LE, SampleFormat.CF32_LE)) {
            val file = Files.createTempFile("wide-iq", ".sigmf").toFile()
            try {
                val rate = 8_192_000
                val samples = rate * ReferenceIq.MAX_DURATION_SECONDS.toLong()
                val zeros = ByteArray(16_384 * format.bytesPerComplex)
                RandomAccessFile(file, "rw").use { disk ->
                    // Seek across silence so even the multi-gigabyte fixture uses very little disk.
                    val sparse = object : OutputStream() {
                        override fun write(b: Int) = disk.write(b)
                        override fun write(b: ByteArray, off: Int, len: Int) {
                            if (b === zeros) disk.seek(disk.filePointer + len)
                            else disk.write(b, off, len)
                        }
                    }
                    SigMfArchive.write(sparse, samples, format, rate, "test", "Zare") { writer ->
                        var first = 0L
                        while (first < samples) {
                            val count = minOf(16_384L, samples - first).toInt()
                            writer.write(BorrowedIqBlock(zeros, count * format.bytesPerComplex, format, first), center)
                            first += count
                        }
                    }
                }
                val contents = SigMfArchive.inspect(file)
                assertEquals(samples, contents.recording.samples)
                assertEquals(format, contents.recording.format)
                assertEquals(rate, SigMfReplaySource(file, contents).replayConfig.sampleRate)
                assertTrue(file.length() <= SigMfArchive.MAX_BYTES)
            } finally {
                file.delete()
            }
        }
    }

    @Test
    fun captureIsIndexedAndReplaysBothCentersWithNativeBytesAndGap() {
        val root = Files.createTempDirectory("sigmf-roundtrip").toFile()
        try {
            val directory = File(root, "iq").apply { mkdir() }
            val file = File(directory, "radio.sigmf")
            val done = CountDownLatch(1)
            var result: Pair<Boolean, String>? = null
            val receiver = ReceiverSettings(mode = DemodMode.NFM)
            val range = 400_000_000L..500_000_000L
            val mode =
                QualifiedMode(
                    "fixture",
                    range,
                    2_000_000,
                    fixedControls =
                        listOf(
                            DeviceControl.Fixed("source.adcResolution", "ADC resolution", "12-bit")
                        ),
                    tunerFilterBandwidthHz = 1_536_000,
                )
            val caps =
                Capabilities(
                    "fixture",
                    SampleFormat.CS16_LE,
                    setOf(mode.sampleRate),
                    range,
                    modeOverrides = listOf(mode),
                )
            val capture =
                SigMfCapture(
                    file,
                    SampleFormat.CS16_LE,
                    2_000_000,
                    5,
                    4096,
                    "RSP1A (test)",
                    "Zare",
                    receiver,
                    438_375_000,
                    100_000,
                    caps,
                ) { ok, message ->
                    result = ok to message
                    done.countDown()
                }
            capture.observeM17Encryption(211)
            val reused = ByteArray(16) { it.toByte() }
            capture.offer(BorrowedIqBlock(reused, 8, SampleFormat.CS16_LE, 210), 438_375_000)
            reused.fill(11)
            capture.sourceGap("Hardware discontinuity")
            capture.offer(BorrowedIqBlock(reused, 16, SampleFormat.CS16_LE, 222), 438_475_000)
            reused.fill(99)
            assertTrue(done.await(3, TimeUnit.SECONDS))
            assertTrue(result?.first == true, result?.second)
            val asset = LibraryFiles.inspect(LibraryFiles.resolve(root, "iq/radio.sigmf"))
            assertEquals(AssetKind.IQ, asset.kind)
            assertEquals(438_475_000L, asset.freqHz)
            assertEquals(2_000_000, asset.sampleRate)
            assertEquals("NFM", asset.mode)
            assertTrue(SigMfArchive.inspect(file).recording.m17EncryptedStreamObserved)
            val source = SigMfReplaySource(file)
            val recorded = source.capabilities.modeFor(source.replayConfig)!!
            assertEquals(1_536_000, recorded.usableBandwidthHz)
            assertEquals("2.000 MS/s · 12-bit", recorded.rateLabel())
            assertTrue(source.capabilities.sampleRatesAt(438_425_000).isEmpty())
            assertEquals(receiver, source.replayReceiver)
            assertEquals(100_000, source.replayOffsetHz)
            val blocks = mutableListOf<BorrowedIqBlock>()
            val acquisition = AcquisitionSession(source, source.replayConfig, ReceiverInput.WP1_CS16)
            acquisition.stream(object : AcquisitionSession.Listener {
                override fun onReady(description: String) = Unit
                override fun onBlock(block: BorrowedIqBlock) {
                    blocks += block.copy(bytes = block.bytes.copyOf(block.byteCount))
                }
            })
            assertEquals(listOf(210L, 222L), blocks.map { it.firstComplexSample })
            assertEquals(listOf(438_375_000L, 438_475_000L), blocks.map { it.recordedCenterHz })
            assertNotNull(blocks.first().discontinuity)
            assertEquals("Hardware discontinuity", blocks.last().discontinuity)
            assertContentEquals(ByteArray(8) { it.toByte() }, blocks.first().bytes)
            assertContentEquals(ByteArray(12) { 11 }, blocks.last().bytes)
            assertEquals(2L, acquisition.explicitDiscontinuities)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun knownGapKeepsUtcAndUncountedLossRequiresANewDatedCapture() {
        val center = 1_090_000_000L
        val rate = 5_120_000
        val t = java.time.Instant.parse("2026-11-21T09:00:00Z")
        val segments =
            listOf(
                SigMf.Segment(0, rate.toLong(), center, time = t),
                SigMf.Segment(100, rate + 150L, center, "50 missing samples"),
                SigMf.Segment(200, rate + 250L, center, "Uncounted hardware loss"),
                SigMf.Segment(300, rate + 350L, center),
                SigMf.Segment(400, 2L * rate, center, time = t.plusSeconds(10)),
            )
        val recording = SigMf.Recording(SampleFormat.CS16_LE, rate, 500, segments, null, null)
        val source =
            SigMfReplaySource(File("clock-only.sigmf"), SigMfArchive.Contents(recording, 0))
        assertNull(source.sampleZeroUtcAt(0))
        assertEquals(t.minusSeconds(1).toEpochMilli(), source.sampleZeroUtcAt(rate + 150L))
        assertNull(source.sampleZeroUtcAt(rate + 250L))
        assertNull(source.sampleZeroUtcAt(rate + 360L))
        assertEquals(t.plusSeconds(8).toEpochMilli(), source.sampleZeroUtcAt(2L * rate + 1))
    }

    @Test
    fun cancelledCaptureNeverPublishesAndDamagedArchiveIsRejected() {
        val root = Files.createTempDirectory("sigmf-invalid").toFile()
        try {
            val output = File(root, "cancel.sigmf")
            val done = CountDownLatch(1)
            var successful = false
            val capture = SigMfCapture(
                output, SampleFormat.CU8, 2_048_000, 2, 4096,
                "RTL (test)", "Zare", ReceiverSettings.DEFAULT, 92_500_000, 0,
            ) { ok, _ -> successful = ok; done.countDown() }
            capture.cancel("Stopped")
            assertTrue(done.await(3, TimeUnit.SECONDS))
            assertFalse(successful)
            assertFalse(output.exists())
            assertTrue(root.listFiles().orEmpty().isEmpty())

            output.outputStream().use {
                SigMfArchive.write(it, 1, SampleFormat.CU8, 2_048_000, "RTL", "Zare") { writer ->
                    writer.write(BorrowedIqBlock(byteArrayOf(9, -2), 2, SampleFormat.CU8, 0), 92_500_000)
                }
            }
            assertEquals(1L, SigMfArchive.inspect(output).recording.samples)
            java.io.RandomAccessFile(output, "rw").use { it.writeByte('X'.code) }
            assertFails { SigMfArchive.inspect(output) }
        } finally {
            root.deleteRecursively()
        }
    }
}
