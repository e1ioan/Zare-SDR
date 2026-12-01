package dev.carpathian.sdr

import dev.carpathian.sdr.core.*
import dev.carpathian.sdr.core.decoders.IqClock
import dev.carpathian.sdr.core.decoders.voice.*
import org.junit.Assert.*
import org.junit.Test

class DmrCallTimelineTest {
    private val source = VoiceSource(IqClock("live", "s1", 2000000, 438475000), 438475000)

    private fun event(
        id: Long = 1,
        sequence: Long = 1,
        kind: VoiceCallEventKind = VoiceCallEventKind.START,
        origin: VoiceSource = source,
    ) =
        VoiceCallEvent(
            kind,
            if (kind == VoiceCallEventKind.END) VoiceCallEventReason.TERMINATOR
            else VoiceCallEventReason.VALIDATED_VOICE,
            origin,
            8589934593L + sequence,
            2,
            VoiceCall(1, 6349, 9999, 1, VoicePrivacy.CLEAR, true, revision = 3, activityId = id),
            sequence = sequence,
        )

    private fun batch(
        events: List<VoiceCallEvent>,
        active: List<VoiceCallEvent> = events.filter { it.kind != VoiceCallEventKind.END },
        lost: Long = 0,
    ) = VoiceCallEventBatch(events, lost, active)

    @Test
    fun startsUpdatesAndEndsProduceOneTimedActivity() {
        val model = DmrCallTimeline()
        val start = event()
        val first = model.accept(batch(listOf(start)), 1000).calls.single()
        assertTrue(first.active)
        assertEquals(1000, first.displayMillis)
        assertNull(first.sourceUtcMillis)
        val update = event(sequence = 2, kind = VoiceCallEventKind.UPDATE)
        val changed = model.accept(batch(listOf(update)), 2000).calls.single()
        assertEquals(first.receivedAtMillis, changed.receivedAtMillis)
        assertEquals(start, changed.start)
        val end = event(sequence = 3, kind = VoiceCallEventKind.END)
        val finished = model.accept(batch(listOf(end)), 3000).calls.single()
        assertFalse(finished.active)
        assertEquals(end, finished.end)
        assertFalse(finished.incomplete)
    }

    @Test
    fun sourceClockUtcIsPreferredOverReceiptTimeIncludingEpochZero() {
        val model = DmrCallTimeline()
        val origin = source.copy(clock = source.clock.copy(sampleZeroUtcMillis = 0))
        val start = event(origin = origin).copy(sample = 2000000)
        val row = model.accept(batch(listOf(start)), 99999).calls.single()
        assertEquals(1000L, row.sourceUtcMillis)
        assertEquals(1000, row.displayMillis)
        assertEquals(99999, row.receivedAtMillis)
    }

    @Test
    fun missingStartOrEndDoesNotInventBoundariesAndReconcilesActiveSet() {
        val model = DmrCallTimeline()
        val update = event(sequence = 5, kind = VoiceCallEventKind.UPDATE)
        val row = model.accept(batch(emptyList(), listOf(update), 2), 5000).calls.single()
        assertNull(row.start)
        assertTrue(row.active)
        assertTrue(row.incomplete)
        val ended = model.accept(batch(emptyList(), emptyList(), 2), 6000).calls.single()
        assertFalse(ended.active)
        assertNull(ended.end)
        assertEquals(5000, ended.receivedAtMillis)
    }

    @Test
    fun duplicateOrOlderEventsDoNotDuplicateOrRewindHistory() {
        val model = DmrCallTimeline()
        val start = event()
        model.accept(batch(listOf(start)), 1000)
        val update = event(sequence = 2, kind = VoiceCallEventKind.UPDATE)
        model.accept(batch(listOf(update)), 2000)
        val row = model.accept(batch(listOf(start), listOf(update)), 3000).calls.single()
        assertEquals(2L, row.latest.sequence)
        assertEquals(1000, row.receivedAtMillis)
    }

    @Test
    fun sourceSegmentRevisionAndActivitySeparateCalls() {
        val model = DmrCallTimeline()
        val a = event()
        val b =
            event(sequence = 2, origin = source.copy(clock = source.clock.copy(segmentId = "s2")))
        val c = event(sequence = 3).let { it.copy(call = it.call.copy(revision = 4)) }
        model.accept(batch(listOf(a)), 1)
        model.accept(batch(listOf(b)), 2)
        val rows = model.accept(batch(listOf(c)), 3).calls
        assertEquals(3, rows.size)
        assertEquals(1, rows.count { it.active })
        assertEquals(3, rows.map { it.identity }.distinct().size)
    }

    @Test
    fun boundedHistoryKeepsBothActiveSlotsAndClearDoesNotEndThem() {
        val model = DmrCallTimeline()
        for (id in 1L..110L) {
            val start = event(id, id * 2)
            val end = event(id, id * 2 + 1, VoiceCallEventKind.END)
            model.accept(batch(listOf(start, end)), id)
        }
        val a = event(111, 223)
        val b = event(112, 224).let { it.copy(call = it.call.copy(slot = 2)) }
        val rows = model.accept(batch(listOf(a, b)), 1000).calls
        assertEquals(102, rows.size)
        val cleared = model.clearHistory().calls
        assertEquals(2, cleared.size)
        assertTrue(cleared.all { it.active })
    }

    @Test
    fun staleDisabledFinishedAndReconfiguredCallsCannotShowActive() {
        val model = DmrCallTimeline()
        val row = model.accept(batch(listOf(event())), 1).calls.single()
        val host = VoiceHost({ _, _, _ -> error("No decoder needed") })
        try {
            val state =
                host
                    .snapshot()
                    .copy(enabled = true, finished = false, source = source, revision = 3)
            assertTrue(row.isCurrent(state))
            assertFalse(row.isCurrent(state.copy(enabled = false)))
            assertFalse(row.isCurrent(state.copy(finished = true)))
            assertFalse(row.isCurrent(state.copy(revision = 4)))
            assertFalse(
                row.isCurrent(
                    state.copy(source = source.copy(clock = source.clock.copy(segmentId = "new")))
                )
            )
        } finally {
            host.close()
        }
    }

    @Test
    fun protectedAndDecryptedRemainDistinctAndCsvRetainsTimestamps() {
        val start =
            event().let {
                it.copy(
                    call =
                        it.call.copy(privacy = VoicePrivacy.PROTECTED, decrypted = true, keyId = 7)
                )
            }
        val row = DmrCallTimeline().accept(batch(listOf(start)), 123456789).calls.single()
        assertEquals("Protected · decrypted", dmrProtectionLabel(row.call))
        val csv = dmrCallsCsv(DmrCallTimelineSnapshot(listOf(row)))
        val bp =
            start.copy(
                call =
                    start.call.copy(
                        algorithm = dev.carpathian.sdr.core.decoders.voice.VoiceKeySpec.MOTOROLA_BP,
                        keyId = null,
                        noAlgorithmHeader = true,
                    )
            )
        val bpRow = DmrCallTimeline().accept(batch(listOf(bp)), 123456789).calls.single()
        val bpCsv = dmrCallsCsv(DmrCallTimelineSnapshot(listOf(bpRow)))
        assertEquals("BP key applied", dmrProtectionLabel(bpRow.call))
        assertTrue(bpCsv.contains("\"protected\",\"false\",\"\",\"\""))
        assertTrue(bpCsv.trimEnd().endsWith("\"true\",\"true\""))
        assertTrue(csv.contains("received_at_ms,source_utc_ms"))
        assertTrue(csv.contains("\"123456789\",\"\""))
        assertTrue(csv.contains("\"protected\",\"true\""))
        assertTrue(dmrCallDetails(row).contains("Source UTC: unknown"))
    }

    @Test
    fun channelNameNeedsAnExactFrequencyAndModeAndDoesNotGuessDuplicates() {
        val channel = Channel("a", "pmr-05", 446056250, DemodMode.NFM, 12500)
        val catalog = ChannelCatalog(channels = listOf(channel))
        assertEquals("pmr-05", dmrChannelName(catalog, channel.freqHz, DemodMode.NFM))
        assertNull(dmrChannelName(catalog, channel.freqHz, DemodMode.AM))
        assertNull(dmrChannelName(catalog, channel.freqHz + 1, DemodMode.NFM))
        assertEquals(
            "Multiple channels",
            dmrChannelName(
                catalog.copy(channels = listOf(channel, channel.copy(id = "b"))),
                channel.freqHz,
                DemodMode.NFM,
            ),
        )
    }
}
