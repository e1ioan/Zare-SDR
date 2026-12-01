package dev.carpathian.sdr.core

import dev.carpathian.sdr.core.decoders.IqClock
import dev.carpathian.sdr.core.decoders.voice.*
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Test

class DmrAutoNativeCaptureTest {
    private val rate = 2_000_000
    private val origin = (1L shl 35) + 19
    private val config = RadioConfig(438_475_000, rate)
    private val settings = ReceiverSettings(mode = DemodMode.NFM)
    private val clock = IqClock("native-rx", "native-segment", rate, config.frequencyHz, 1_700_000_000_000)
    private val source = VoiceSource(clock, config.frequencyHz + 12_500)

    private fun batch(vararg events: VoiceCallEvent, lost: Long = 0) =
        VoiceCallEventBatch(events.toList(), lost, emptyList())

    private fun call(first: Long, kind: VoiceCallEventKind = VoiceCallEventKind.START,
        slot: Int = 1, privacy: VoicePrivacy = VoicePrivacy.CLEAR,
        reason: VoiceCallEventReason = VoiceCallEventReason.VALIDATED_VOICE) =
        VoiceCallEvent(kind, reason, source, first, 0,
            VoiceCall(slot, 1, 91, 1, privacy, true, revision = 4, activityId = 7))

    private fun input(first: Long, count: Int = 4032, gap: String? = null,
        format: SampleFormat = SampleFormat.CS16_LE, src: VoiceSource = source): DmrAutoCapture.Input {
        val bytes = ByteArray(count * format.bytesPerComplex) {
            ((first * format.bytesPerComplex + it) % 251).toByte()
        }
        return DmrAutoCapture.Input(src, config, settings, first, bytes, bytes.size,
            clock.utcMillis(first)!!, format, gap, "Synthetic native IQ")
    }

    private fun files(dir: File) = dir.listFiles()!!.filter { it.extension == "sigmf" }
    private fun data(file: File): ByteArray {
        val out = ByteArrayOutputStream()
        SigMfArchive.readBlocks(file, SigMfArchive.inspect(file)) { _, b ->
            out.write(b.bytes, 0, b.byteCount)
            true
        }
        return out.toByteArray()
    }

    @Test
    fun cs16BytesMetadataAndRolloverKeepEveryOriginalSample() {
        val dir = Files.createTempDirectory("auto-native-roll").toFile()
        try {
            val notices = mutableListOf<String>()
            val engine = DmrAutoCapture(dir, maxClipSeconds = 1) { notices += it }
            engine.setMode(2)
            var first = origin
            var i = 0
            val through = origin + 2L * rate + 121
            while (first < through) {
                val count = minOf(intArrayOf(4032, 1, 16384, 257)[i++ % 4].toLong(), through - first).toInt()
                engine.ingest(input(first, count), if (first == origin) batch(call(first)) else batch())
                assertTrue(engine.retainedBytes <= 2L * rate * 4 + 2 * 16384 * 4)
                first += count
            }
            engine.stop()
            val saved = files(dir).sortedBy { SigMfArchive.inspect(it).recording.segments.first().globalIndex }
            assertEquals(listOf(rate.toLong(), rate.toLong(), 121L), saved.map { SigMfArchive.inspect(it).recording.samples })
            var next = origin
            for (f in saved) {
                val r = SigMfArchive.inspect(f).recording
                assertEquals(SampleFormat.CS16_LE, r.format)
                assertEquals(rate, r.sampleRate)
                assertEquals(config.frequencyHz, r.segments.single().centerHz)
                assertEquals(next, r.segments.single().globalIndex)
                assertEquals(clock.utcMillis(next), r.segments.single().time!!.toEpochMilli())
                assertEquals(source.clock.sourceId, r.sourceId)
                assertEquals(source.clock.segmentId, r.segmentId)
                assertEquals(settings, r.receiver)
                assertEquals(12500, r.offsetHz)
                assertEquals(AssetKind.IQ, LibraryFiles.inspect(f).kind)
                val bytes = data(f)
                for (i in bytes.indices) assertEquals(((next * 4 + i) % 251).toByte(), bytes[i])
                next += r.samples
            }
            assertEquals(through, next)
            assertTrue(notices.any { it.contains("1.000 s clip limit") })
            assertTrue(dir.listFiles()!!.none { it.extension == "partial" })
        } finally { dir.deleteRecursively() }
    }

    @Test
    fun cs16PrerollAndThreeSecondTailUseTheOriginalClock() {
        val dir = Files.createTempDirectory("auto-native-tail").toFile()
        try {
            val e = DmrAutoCapture(dir) {}
            e.setMode(1)
            for (n in 0 until 1500) e.ingest(input(origin + n * 4032L), batch())
            val trigger = origin + 1500 * 4032L
            e.ingest(input(trigger), batch(call(trigger)))
            val end = trigger + 4032
            e.ingest(input(end), batch(call(end, VoiceCallEventKind.END,
                reason = VoiceCallEventReason.TERMINATOR)))
            var at = end + 4032
            val through = end + 3L * rate
            while (at < through + 4032) {
                e.ingest(input(at), batch())
                at += 4032
            }
            e.stop()
            val f = files(dir).single()
            val contents = SigMfArchive.inspect(f)
            val keep = 1501L * 4032 - 2L * rate
            val expectedFirst = origin + maxOf(1500L * 4032 - 2L * rate, keep / 16384 * 16384)
            assertEquals(expectedFirst, contents.recording.segments.single().globalIndex)
            assertEquals(through - expectedFirst, contents.recording.samples)
            var next = expectedFirst
            SigMfArchive.readBlocks(f, contents) { _, b ->
                assertEquals(next, b.firstComplexSample)
                for (k in 0 until b.byteCount)
                    assertEquals(((next * 4 + k) % 251).toByte(), b.bytes[k])
                next += b.complexCount
                true
            }
            assertEquals(through, next)
        } finally { dir.deleteRecursively() }
    }

    @Test
    fun wideRateAndRetuneChangesFinishContiguousNativeClips() {
        val dir = Files.createTempDirectory("auto-native-wide").toFile()
        try {
            val notices = mutableListOf<String>()
            val e = DmrAutoCapture(dir) { notices += it }
            e.setMode(2)
            e.ingest(input(origin), batch(call(origin)))
            val wideConfig = config.copy(sampleRate = 5_120_000, frequencyHz = config.frequencyHz + 10000)
            val wideSource = VoiceSource(clock.copy(sampleRate = wideConfig.sampleRate,
                hardwareCenterHz = wideConfig.frequencyHz, segmentId = "wide"), wideConfig.frequencyHz + 12500)
            val first = origin + 4032
            val b = input(first).copy(source = wideSource, config = wideConfig)
            e.ingest(b, batch(call(first).copy(source = wideSource)))
            assertEquals(1, files(dir).size)
            val recordedLimit = notices.last { it.startsWith("Recording DMR IQ") }
                .substringAfter(" · ").substringBefore(" s").toDouble()
            assertTrue(recordedLimit > 0 && recordedLimit <= 52.378)
            e.stop()
            val recordings = files(dir).map { SigMfArchive.inspect(it).recording }
            assertEquals(setOf(rate, 5_120_000), recordings.map { it.sampleRate }.toSet())
            assertEquals(setOf(config.frequencyHz, wideConfig.frequencyHz),
                recordings.map { it.segments.single().centerHz }.toSet())
            assertTrue(recordings.all { it.samples == 4032L && it.format == SampleFormat.CS16_LE })
        } finally { dir.deleteRecursively() }
    }

    @Test
    fun narrowModeOffsetsNearTheCapturedEdgeRemainReplayable() {
        val dir = Files.createTempDirectory("auto-native-offset").toFile()
        try {
            val nearEdge = source.copy(channelHz = config.frequencyHz + rate / 2 - 8000)
            val e = DmrAutoCapture(dir) {}
            e.setMode(2)
            e.ingest(input(origin, src = nearEdge), batch(call(origin).copy(source = nearEdge)))
            e.stop()
            assertEquals(rate / 2 - 8000, SigMfArchive.inspect(files(dir).single()).recording.offsetHz)
        } finally { dir.deleteRecursively() }
    }

    @Test
    fun tinyInputsCannotAccumulateUnboundedPrerollEntries() {
        val dir = Files.createTempDirectory("auto-native-tiny").toFile()
        try {
            val e = DmrAutoCapture(dir) {}
            e.setMode(1)
            for (n in 0 until 40000) e.ingest(input(origin + n, 1), batch())
            assertEquals(3L * 16384 * 4, e.retainedBytes)
            e.stop()
            assertEquals(0L, e.retainedBytes)
        } finally { dir.deleteRecursively() }
    }

    @Test
    fun nativeByteBudgetsIncludeArchiveOverheadAtBothRates() {
        val huge = Long.MAX_VALUE
        assertEquals(120_000_000L, DmrAutoCapture.clipSamples(rate, SampleFormat.CS16_LE, 0, huge))
        val wide = DmrAutoCapture.clipSamples(5_120_000, SampleFormat.CS16_LE, 0, huge)
        assertTrue(wide < 60L * 5_120_000)
        assertTrue(wide * 4 + SigMfArchive.MAX_OVERHEAD_BYTES <= DmrAutoCapture.STORAGE_BUDGET_BYTES)
        assertTrue((wide + 1) * 4 + SigMfArchive.MAX_OVERHEAD_BYTES > DmrAutoCapture.STORAGE_BUDGET_BYTES)
        assertEquals(0L, DmrAutoCapture.clipSamples(rate, SampleFormat.CS16_LE,
            DmrAutoCapture.STORAGE_BUDGET_BYTES, huge))
        val free = DmrAutoCapture.FREE_SPACE_RESERVE_BYTES + SigMfArchive.MAX_OVERHEAD_BYTES + 4032L * 4 + 3
        assertEquals(4032L, DmrAutoCapture.clipSamples(rate, SampleFormat.CS16_LE, 0, free))
        assertEquals(8065L, DmrAutoCapture.clipSamples(rate, SampleFormat.CU8, 0, free))
    }

    @Test
    fun explicitAndInferredGapsDiscardOnlyThePartialClip() {
        for (explicit in listOf(false, true)) {
            val dir = Files.createTempDirectory("auto-native-gap").toFile()
            try {
                val e = DmrAutoCapture(dir) {}
                e.setMode(2)
                e.ingest(input(origin), batch(call(origin)))
                e.boundary("Manual IQ capture")
                val kept = files(dir).single()
                val first = origin + 4032
                e.ingest(input(first), batch(call(first)))
                e.ingest(input(first + if (explicit) 4032 else 4033, gap = if (explicit) "lost" else null), batch())
                e.stop()
                assertEquals(listOf(kept), files(dir))
                assertTrue(dir.listFiles()!!.none { it.extension == "partial" })
            } finally { dir.deleteRecursively() }
        }
    }

    @Test
    fun switchingToAllCallsResumesAlreadyActiveClearAndProtectedCalls() {
        for (privacy in listOf(VoicePrivacy.CLEAR, VoicePrivacy.PROTECTED)) {
            val dir = Files.createTempDirectory("auto-mode-switch").toFile()
            try {
                val engine = DmrAutoCapture(dir) {}
                val active = call(origin, privacy = privacy)
                engine.setMode(1)
                engine.ingest(input(origin), batch(active))
                assertEquals(privacy == VoicePrivacy.CLEAR, engine.recording)
                engine.setMode(2)
                val current = input(origin + 4032)
                engine.ingest(current, VoiceCallEventBatch(emptyList(), 0, listOf(active)))
                assertTrue(engine.recording)
                engine.stop()
                val resumed = files(dir).single {
                    SigMfArchive.inspect(it).recording.segments.first().globalIndex == current.first
                }
                assertArrayEquals(current.bytes, data(resumed))
            } finally {
                dir.deleteRecursively()
            }
        }
    }

    @Test
    fun armingWaitsForTheDecoderSnapshotAndKeepsAvailablePreRoll() {
        val dir = Files.createTempDirectory("auto-delayed-call").toFile()
        try {
            val engine = DmrAutoCapture(dir) {}
            engine.setMode(2)
            val first = input(origin)
            val second = input(origin + 4032)
            engine.ingest(first, batch())
            assertFalse(engine.recording)
            engine.ingest(second, VoiceCallEventBatch(emptyList(), 0, listOf(call(origin))))
            assertTrue(engine.recording)
            engine.stop()
            assertArrayEquals(first.bytes + second.bytes, data(files(dir).single()))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun activeCallSnapshotDoesNotRestartRecordingAfterAnIqGap() {
        val dir = Files.createTempDirectory("auto-mode-gap").toFile()
        try {
            val engine = DmrAutoCapture(dir) {}
            val protected = call(origin, privacy = VoicePrivacy.PROTECTED)
            engine.setMode(2)
            engine.ingest(input(origin), batch(protected))
            assertTrue(engine.recording)
            engine.ingest(input(origin + 4032, gap = "Known gap"),
                VoiceCallEventBatch(emptyList(), 0, listOf(protected)))
            assertFalse(engine.recording)
            engine.stop()
            assertTrue(files(dir).isEmpty())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun bothSlotsAndPrivacyPoliciesUseSuppliedActivityIdentity() {
        for (mode in 1..2) {
            val dir = Files.createTempDirectory("auto-native-policy").toFile()
            try {
                val e = DmrAutoCapture(dir) {}
                e.setMode(mode)
                e.ingest(input(origin), batch(call(origin, privacy = VoicePrivacy.PROTECTED)))
                assertEquals(mode == 2, e.recording)
                e.ingest(input(origin + 4032), batch(call(origin + 4032, privacy = VoicePrivacy.CLEAR)))
                assertTrue(e.recording)
                e.ingest(input(origin + 8064), batch(call(origin + 8064, slot = 2)))
                e.events(batch(call(origin + 8064, VoiceCallEventKind.END, reason = VoiceCallEventReason.TERMINATOR)))
                var next = origin + 12096
                while (next < origin + 4L * rate) {
                    e.ingest(input(next), batch())
                    next += 4032
                }
                assertTrue("The other slot retains the same revision/activity independently", e.recording)
                e.events(batch(call(next - 4032, VoiceCallEventKind.END, slot = 2, reason = VoiceCallEventReason.KEY_CHANGED)))
                assertFalse(e.recording)
                assertEquals(1, files(dir).size)
                val text = files(dir).single().readBytes().toString(Charsets.ISO_8859_1)
                assertFalse(text.contains("keyId"))
                assertFalse(text.contains("algorithm"))
                e.stop()
            } finally { dir.deleteRecursively() }
        }
    }

    @Test
    fun sourceAndFormatBoundariesFinishValidClipsWhileEventLossDiscards() {
        val dir = Files.createTempDirectory("auto-native-boundary").toFile()
        try {
            val e = DmrAutoCapture(dir) {}
            e.setMode(2)
            e.ingest(input(origin), batch(call(origin)))
            e.ingest(input(origin + 4032, format = SampleFormat.CU8), batch())
            assertEquals(1, files(dir).size)
            val changed = source.copy(clock = clock.copy(segmentId = "new"))
            e.ingest(input(origin + 8064, src = changed), batch(call(origin + 8064).copy(source = changed)))
            assertTrue(e.recording)
            e.events(batch(lost = 1))
            assertFalse(e.recording)
            assertEquals(1, files(dir).size)
            e.stop()
        } finally { dir.deleteRecursively() }
    }

    @Test
    fun keyBoundaryFollowedByAStartWaitsForFreshIq() {
        val dir = Files.createTempDirectory("auto-native-key-boundary").toFile()
        try {
            val e = DmrAutoCapture(dir) {}
            e.setMode(2)
            e.ingest(input(origin), batch(call(origin)))
            val end = call(origin + 4032, VoiceCallEventKind.END, reason = VoiceCallEventReason.KEY_CHANGED)
            val next = call(origin + 4032).let {
                it.copy(call = it.call.copy(revision = 5, activityId = 8))
            }
            e.events(batch(end, next))
            assertFalse(e.recording)
            e.ingest(input(origin + 4032), batch())
            assertTrue(e.recording)
            e.stop()
            val captures = files(dir).map { SigMfArchive.inspect(it).recording }.sortedBy { it.segments.first().globalIndex }
            assertEquals(listOf(origin, origin + 4032), captures.map { it.segments.single().globalIndex })
            assertEquals(listOf(4032L, 4032L), captures.map { it.samples })
        } finally { dir.deleteRecursively() }
    }

    @Test
    fun decoderInputLossDiscardsAnActivePartial() {
        for (reason in listOf(VoiceCallEventReason.INPUT_GAP, VoiceCallEventReason.INPUT_OVERFLOW,
            VoiceCallEventReason.FAILURE)) {
            val dir = Files.createTempDirectory("auto-native-decoder-loss").toFile()
            try {
                val e = DmrAutoCapture(dir) {}
                e.setMode(2)
                e.ingest(input(origin), batch(call(origin)))
                e.events(batch(call(origin, VoiceCallEventKind.END, reason = reason)))
                e.stop()
                assertTrue(files(dir).isEmpty())
                assertTrue(dir.listFiles()!!.none { it.extension == "partial" })
            } finally { dir.deleteRecursively() }
        }
    }

    @Test
    fun staleEventsCannotStartNewEpochAndInvalidPublicationIsDiscarded() {
        val dir = Files.createTempDirectory("auto-native-stale").toFile()
        try {
            val e = DmrAutoCapture(dir, canPublish = { false }) {}
            e.setMode(2)
            e.ingest(input(origin + 4032), batch(call(origin)))
            assertFalse(e.recording)
            e.ingest(input(origin + 8064), batch(call(origin + 8064)))
            assertTrue(e.recording)
            val stale = call(origin + 8064, VoiceCallEventKind.END, reason = VoiceCallEventReason.KEY_CHANGED)
            e.events(batch(stale.copy(call = stale.call.copy(revision = 3))))
            assertTrue("A retired activity cannot close the current clip", e.recording)
            e.stop()
            assertTrue(files(dir).isEmpty())
            assertTrue(dir.listFiles()!!.none { it.extension == "partial" })
        } finally { dir.deleteRecursively() }
    }

    @Test
    fun interruptedCleanupAndStorageFailureRemainExplicit() {
        val dir = Files.createTempDirectory("auto-native-fail").toFile()
        try {
            val partial = File(dir, "DMR-auto-old.sigmf.partial").apply { writeText("incomplete") }
            val manual = File(dir, "manual.sigmf.partial").apply { writeText("keep") }
            DmrAutoCapture(dir) {}.discardInterrupted()
            assertFalse(partial.exists())
            assertTrue(manual.exists())
            val impossible = File(dir, "not-a-directory").apply { writeText("occupied") }
            val notices = mutableListOf<String>()
            val e = DmrAutoCapture(impossible) { notices += it }
            e.setMode(2)
            e.ingest(input(origin), batch(call(origin)))
            assertFalse(e.recording)
            assertTrue(notices.any { it.startsWith("Auto IQ stopped") })
        } finally { dir.deleteRecursively() }
    }
}
