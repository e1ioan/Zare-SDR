package dev.carpathian.sdr.core

import dev.carpathian.sdr.core.decoders.IqClock
import dev.carpathian.sdr.core.decoders.voice.*
import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Test

class DmrAutoCaptureTest {
    private val rate = 1024000
    private val config = RadioConfig(438475000, rate, 14)
    private val receiver = ReceiverSettings(mode = DemodMode.NFM)
    private val source =
        VoiceSource(IqClock("rx", "rx", rate, config.frequencyHz), config.frequencyHz)

    private fun event(
        first: Long,
        kind: VoiceCallEventKind,
        privacy: VoicePrivacy = VoicePrivacy.CLEAR,
        reason: VoiceCallEventReason = VoiceCallEventReason.VALIDATED_VOICE,
    ) =
        VoiceCallEvent(
            kind,
            reason,
            source,
            first,
            0,
            VoiceCall(1, 1, 91, 1, privacy, true, 1, 1, activityId = 1),
        )

    private fun batch(vararg events: VoiceCallEvent, lost: Long = 0) =
        VoiceCallEventBatch(events.toList(), lost, emptyList())

    private fun feed(e: DmrAutoCapture, first: Long, events: VoiceCallEventBatch = batch()) {
        val bytes = ByteArray(32768) { ((first * 2 + it) % 251).toByte() }
        e.ingest(
            DmrAutoCapture.Input(
                source,
                config,
                receiver,
                first,
                bytes,
                bytes.size,
                100000 + first * 1000 / rate,
            ),
            events,
        )
    }

    @Test
    fun exactPrerollTailAndPayloadAreContiguous() {
        val dir = Files.createTempDirectory("auto-iq").toFile()
        try {
            val engine = DmrAutoCapture(dir) {}
            engine.setMode(1)
            for (i in 0 until 192) feed(engine, i * 16384L)
            val trigger = 192 * 16384L
            feed(engine, trigger, batch(event(trigger, VoiceCallEventKind.START)))
            val end = trigger + 16384
            feed(
                engine,
                end,
                batch(event(end, VoiceCallEventKind.END, reason = VoiceCallEventReason.TERMINATOR)),
            )
            for (i in 194 until 400) feed(engine, i * 16384L)
            engine.stop()
            val f = dir.listFiles()!!.single { it.extension == "sigmf" }
            val info = SigMfArchive.inspect(f).recording
            val begin =
                trigger + 16384 -
                    2L * rate // available rolling two-second buffer includes trigger block
            assertEquals(end + 3L * rate - begin, info.samples)
            val data = java.io.ByteArrayOutputStream()
            SigMfArchive.readBlocks(f, SigMfArchive.inspect(f)) { _, block ->
                data.write(block.bytes, 0, block.byteCount)
                true
            }
            val bytes = data.toByteArray()
            for (i in bytes.indices) assertEquals(((begin * 2 + i) % 251).toByte(), bytes[i])
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun protectedPolicyGapsAndEventLossFailExplicitly() {
        val dir = Files.createTempDirectory("auto-gates").toFile()
        val messages = mutableListOf<String>()
        try {
            val e = DmrAutoCapture(dir) { messages += it }
            e.setMode(1)
            feed(e, 0, batch(event(0, VoiceCallEventKind.START, VoicePrivacy.PROTECTED)))
            assertFalse(e.recording)
            e.setMode(2)
            feed(e, 16384, batch(event(16384, VoiceCallEventKind.START, VoicePrivacy.PROTECTED)))
            assertTrue(e.recording)
            e.boundary("overflow", true)
            assertTrue(dir.listFiles()!!.none { it.extension == "sigmf" })
            feed(e, 32768, batch(event(32768, VoiceCallEventKind.START)))
            e.events(batch(lost = 1))
            assertFalse(e.recording)
            assertTrue(messages.any { it.contains("call-event loss") })
            assertTrue(dir.listFiles()!!.none { it.extension == "sigmf" })
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun longCallsSplitAtSixtySecondsWithoutDuplicateSamples() {
        val dir = Files.createTempDirectory("auto-split").toFile()
        try {
            val e = DmrAutoCapture(dir) {}
            e.setMode(1)
            feed(e, 0, batch(event(0, VoiceCallEventKind.START)))
            for (i in 1..3800) feed(e, i * 16384L)
            e.stop()
            val sizes =
                dir.listFiles()!!
                    .filter { it.extension == "sigmf" }
                    .map { SigMfArchive.inspect(it).recording.samples }
                    .sortedDescending()
            assertEquals(2, sizes.size)
            assertEquals(60L * rate, sizes[0])
            assertEquals(3801L * 16384, sizes.sum())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun overlappingSlotsKeepOneClipAndGapDiscardsOnlyUnfinishedClip() {
        val dir = Files.createTempDirectory("auto-overlap").toFile()
        try {
            val e = DmrAutoCapture(dir) {}
            e.setMode(1)
            val a = event(0, VoiceCallEventKind.START)
            val b =
                event(16384, VoiceCallEventKind.START).let {
                    it.copy(call = it.call.copy(slot = 2, activityId = 2))
                }
            feed(e, 0, batch(a))
            feed(e, 16384, batch(b))
            feed(
                e,
                32768,
                batch(
                    a.copy(
                        kind = VoiceCallEventKind.END,
                        sample = 32768,
                        reason = VoiceCallEventReason.TERMINATOR,
                    )
                ),
            )
            for (i in 3..210) feed(e, i * 16384L)
            assertTrue("Slot two keeps the clip open beyond slot one's tail", e.recording)
            e.boundary("Manual IQ capture")
            val saved = dir.listFiles()!!.single { it.extension == "sigmf" }
            assertEquals(211L * 16384, SigMfArchive.inspect(saved).recording.samples)
            feed(e, 4000000, batch(event(4000000, VoiceCallEventKind.START)))
            feed(e, 5000000) // Unannounced original IQ gap.
            assertFalse(e.recording)
            assertEquals(listOf(saved), dir.listFiles()!!.filter { it.extension == "sigmf" })
            assertTrue(dir.listFiles()!!.none { it.extension == "partial" })
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun restartRemovesOnlyUnpublishedAutomaticClips() {
        val dir = Files.createTempDirectory("auto-restart").toFile()
        try {
            val partial =
                java.io.File(dir, "DMR-auto-old.asdriq.partial").apply { writeText("unfinished") }
            val complete = java.io.File(dir, "DMR-auto-kept.asdriq").apply { writeText("keep") }
            val manual = java.io.File(dir, "manual.asdriq.partial").apply { writeText("keep") }
            DmrAutoCapture(dir) {}.discardInterrupted()
            assertFalse(partial.exists())
            assertEquals("keep", complete.readText())
            assertEquals("keep", manual.readText())
        } finally {
            dir.deleteRecursively()
        }
    }
}
