package dev.carpathian.sdr

import dev.carpathian.sdr.core.decoders.IqClock
import dev.carpathian.sdr.core.decoders.voice.*
import org.junit.Assert.*
import org.junit.Test

class DmrUnreadTest {
    private fun event(n: Long) =
        VoiceDataEvent(
            VoiceDataKind.MESSAGE,
            VoiceSource(IqClock("live", "s", 1024000, 446056250), 446056250),
            1,
            1,
            1,
            VoiceDataPosition(n),
            VoiceDataPosition(n),
            6349,
            9999,
            null,
            1,
            VoiceInputKind.MOBILE,
            true,
            2,
            4,
            VoiceDataFormat.MOTOROLA_TMS,
            VoicePrivacy.CLEAR,
            VoiceDataReason.NONE,
            7,
            text = "Test",
            sequence = n,
        )

    private val emptyCalls = DmrCallTimelineSnapshot()

    @Test
    fun badgesClearIndependentlyOnViewingTheirTab() {
        val tracker = DmrUnread()
        val message = event(1)
        val snapshot = DmrMessageSnapshot(messages = listOf(message), stations = listOf(message))
        assertEquals(listOf(0, 1, 1, 0), tracker.update(snapshot, emptyCalls))
        val token = tracker.open(1)
        assertEquals(listOf(0, 0, 1, 0), tracker.counts())
        tracker.close(token)
        assertEquals(listOf(0, 0, 1, 0), tracker.update(snapshot, emptyCalls))
    }

    @Test
    fun visibleTabAcknowledgesLiveArrivalsButClosedTabDoesNot() {
        val tracker = DmrUnread()
        val token = tracker.open(1)
        assertEquals(
            0,
            tracker.update(DmrMessageSnapshot(messages = listOf(event(1))), emptyCalls)[1],
        )
        tracker.close(token)
        assertEquals(
            1,
            tracker.update(DmrMessageSnapshot(messages = listOf(event(2), event(1))), emptyCalls)[1],
        )
    }

    @Test
    fun oldLifecycleDisposalCannotCloseNewTabOrLoseBadges() {
        val tracker = DmrUnread()
        val old = tracker.open(1)
        tracker.open(2)
        tracker.close(old)
        assertEquals(
            listOf(0, 1, 0, 0),
            tracker.update(
                DmrMessageSnapshot(messages = listOf(event(1)), stations = listOf(event(1))),
                emptyCalls,
            ),
        )
    }

    @Test
    fun boundedRetentionDeleteAndClearRemoveOnlyRetainedUnreadItems() {
        val tracker = DmrUnread()
        assertEquals(
            100,
            tracker.update(DmrMessageSnapshot(messages = (1L..100).map(::event)), emptyCalls)[1],
        )
        assertEquals(
            1,
            tracker.update(DmrMessageSnapshot(messages = listOf(event(101))), emptyCalls)[1],
        )
        assertEquals(0, tracker.update(DmrMessageSnapshot(), emptyCalls)[1])
    }

    @Test
    fun sameSequenceFromNewSourceSegmentCountsAsNew() {
        val tracker = DmrUnread()
        val first = event(1)
        tracker.update(DmrMessageSnapshot(messages = listOf(first)), emptyCalls)
        val token = tracker.open(1)
        tracker.close(token)
        val second =
            first.copy(
                source = first.source.copy(clock = first.source.clock.copy(segmentId = "new"))
            )
        assertEquals(
            1,
            tracker.update(DmrMessageSnapshot(messages = listOf(second)), emptyCalls)[1],
        )
    }

    @Test
    fun newLocationsAndCallsHaveIndependentBadges() {
        val tracker = DmrUnread()
        val location =
            event(1)
                .copy(
                    kind = VoiceDataKind.LOCATION_REPORT,
                    text = null,
                    format = VoiceDataFormat.NMEA_RMC,
                    sap = 3,
                    validation = 19,
                    location = VoiceLocation(VoiceFixValidity.VALID, 41.0, -8.0),
                )
        val report = DmrPacketReport(location, "test")
        val start =
            VoiceCallEvent(
                VoiceCallEventKind.START,
                VoiceCallEventReason.VALIDATED_VOICE,
                location.source,
                1,
                0,
                VoiceCall(1, 1, 91, 1, VoicePrivacy.CLEAR, true, revision = 1, activityId = 1),
                sequence = 1,
            )
        val calls =
            DmrCallTimeline().accept(VoiceCallEventBatch(listOf(start), 0, listOf(start)), 1000)
        assertEquals(
            listOf(1, 0, 0, 1),
            tracker.update(DmrMessageSnapshot(locations = listOf(report)), calls),
        )
        val token = tracker.open(3)
        assertEquals(listOf(1, 0, 0, 0), tracker.counts())
        tracker.close(token)
    }
}
