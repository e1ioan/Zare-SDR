package dev.carpathian.sdr

import dev.carpathian.sdr.core.decoders.IqClock
import dev.carpathian.sdr.core.decoders.voice.*
import org.junit.Assert.*
import org.junit.Test

class DmrCallContinuationTest {
    private val source = VoiceSource(IqClock("live", "segment", 2000000, 438475000), 438475000)
    private val base = 8589934593L

    private fun event(
        id: Long,
        seq: Long,
        sample: Long = base,
        kind: VoiceCallEventKind = VoiceCallEventKind.START,
        reason: VoiceCallEventReason = VoiceCallEventReason.VALIDATED_VOICE,
    ) =
        VoiceCallEvent(
            kind,
            reason,
            source,
            sample,
            0,
            VoiceCall(
                1,
                6349,
                268,
                1,
                VoicePrivacy.CLEAR,
                true,
                callId = id,
                revision = 3,
                activityId = id,
            ),
            sequence = seq,
        )

    private fun end(
        id: Long = 1,
        seq: Long = 2,
        sample: Long = base,
        reason: VoiceCallEventReason = VoiceCallEventReason.TIMEOUT,
    ) = event(id, seq, sample, VoiceCallEventKind.END, reason)

    private fun feed(model: DmrCallTimeline, event: VoiceCallEvent, received: Long = 1000) =
        model.accept(
            VoiceCallEventBatch(
                listOf(event),
                0,
                if (event.kind == VoiceCallEventKind.END) emptyList() else listOf(event),
            ),
            received,
        )

    private fun ended(model: DmrCallTimeline = DmrCallTimeline()): DmrCallTimeline {
        feed(model, event(1, 1))
        feed(model, end())
        return model
    }

    @Test
    fun timeoutResumeKeepsIdentityStartAndReceiptButUsesCurrentNativeActivity() {
        val model = ended()
        val original = event(1, 1)
        val resume = event(2, 3, base + 1000000)
        val row = feed(model, resume, 9000).calls.single()
        assertEquals(original.identity(), row.identity)
        assertEquals(original, row.start)
        assertEquals(1000L, row.receivedAtMillis)
        assertEquals(resume, row.latest)
        assertEquals(2L, row.call.activityId)
        assertEquals(1, row.resumptions)
        assertTrue(row.active)
        assertNull(row.end)
        assertFalse(row.incomplete)
    }

    @Test
    fun fractionalBoundaryIsInclusiveAndDoesNotRoundAwayThirds() {
        val exact = feed(ended(), event(2, 3, base + 2000000)).calls
        assertEquals(1, exact.size)
        val over = feed(ended(), event(2, 3, base + 2000000).copy(third = 1)).calls
        assertEquals(2, over.size)
        val m = DmrCallTimeline()
        feed(m, event(1, 1))
        feed(m, end().copy(third = 1))
        assertEquals(2, feed(m, event(2, 3, base)).calls.size)
        assertEquals(2, feed(ended(), event(2, 3, base - 1)).calls.size)
    }

    @Test
    fun windowUsesSourceRateAtEverySupportedRate() {
        for (rate in listOf(1024000, 2048000, 2000000, 5120000)) {
            val origin = source.copy(clock = source.clock.copy(sampleRate = rate))
            val m = DmrCallTimeline()
            feed(m, event(1, 1).copy(source = origin))
            feed(m, end().copy(source = origin))
            assertEquals(1, feed(m, event(2, 3, base + rate).copy(source = origin)).calls.size)
        }
    }

    @Test
    fun wallClockChangesAndBatchedDeliveryDoNotAffectWindow() {
        val m = ended()
        assertEquals(1, feed(m, event(2, 3, base + 10), -50000).calls.size)
        val later = feed(ended(), event(2, 3, base + 2000001), 1000).calls
        assertEquals(2, later.size)
    }

    @Test
    fun validTerminatorAndEveryNonTimeoutBoundarySeparateCalls() {
        for (reason in VoiceCallEventReason.entries.filter { it != VoiceCallEventReason.TIMEOUT }) {
            val m = DmrCallTimeline()
            feed(m, event(1, 1))
            feed(m, end(reason = reason))
            assertEquals(reason.name, 2, feed(m, event(2, 3, base + 1)).calls.size)
        }
    }

    @Test
    fun everyIdentityChangeSeparatesCalls() {
        val c = event(2, 3, base + 1)
        val mutations =
            listOf(
                c.copy(source = source.copy(channelHz = source.channelHz + 12500)),
                c.copy(source = source.copy(clock = source.clock.copy(segmentId = "other"))),
                c.copy(source = source.copy(clock = source.clock.copy(sourceId = "other"))),
                c.copy(call = c.call.copy(revision = 4)),
                c.copy(call = c.call.copy(radio = 77)),
                c.copy(call = c.call.copy(destination = 99)),
                c.copy(call = c.call.copy(color = 2)),
                c.copy(call = c.call.copy(group = false)),
                c.copy(call = c.call.copy(slot = 2)),
                c.copy(call = c.call.copy(privacy = VoicePrivacy.PROTECTED)),
                c.copy(call = c.call.copy(inputKind = VoiceInputKind.DIRECT)),
                c.copy(call = c.call.copy(slotKnown = false)),
            )
        for (changed in mutations) assertEquals(
            changed.toString(),
            2,
            feed(ended(), changed).calls.size,
        )
    }

    @Test
    fun incompleteOrUnknownIdentityDoesNotMerge() {
        val c = event(2, 3, base + 1)
        for (call in
            listOf(
                c.call.copy(radio = null),
                c.call.copy(destination = null),
                c.call.copy(color = null),
                c.call.copy(group = null),
                c.call.copy(privacy = VoicePrivacy.UNKNOWN),
            )) {
            val m = DmrCallTimeline()
            feed(m, event(1, 1).copy(call = call.copy(activityId = 1)))
            feed(m, end().copy(call = call.copy(activityId = 1)))
            assertEquals(2, feed(m, c.copy(call = call)).calls.size)
        }
    }

    private fun protected(
        e: VoiceCallEvent,
        algorithm: Int? = VoiceKeySpec.AES_256,
        key: Int? = 7,
    ) =
        e.copy(
            call =
                e.call.copy(
                    privacy = VoicePrivacy.PROTECTED,
                    decrypted = true,
                    algorithm = algorithm,
                    keyId = key,
                )
        )

    @Test
    fun protectedCallRequiresMatchingKnownAlgorithmAndKeyId() {
        for ((algorithm, key) in
            listOf(
                VoiceKeySpec.AES_256 to 7,
                VoiceKeySpec.AES_128 to 7,
                VoiceKeySpec.AES_256 to 8,
                null to 7,
                VoiceKeySpec.AES_256 to null,
            )) {
            val m = DmrCallTimeline()
            feed(m, protected(event(1, 1)))
            feed(m, protected(end()))
            val rows = feed(m, protected(event(2, 3, base + 1), algorithm, key)).calls
            assertEquals(if (algorithm == VoiceKeySpec.AES_256 && key == 7) 1 else 2, rows.size)
            assertTrue(rows.all { it.call.privacy == VoicePrivacy.PROTECTED })
        }
    }

    @Test
    fun eachSupportedKeyedProfileCanContinueWithoutReclassification() {
        for (algorithm in listOf(VoiceKeySpec.ARC4, VoiceKeySpec.AES_128, VoiceKeySpec.AES_256)) {
            val m = DmrCallTimeline()
            feed(m, protected(event(1, 1), algorithm))
            feed(m, protected(end(), algorithm))
            assertEquals(
                1,
                feed(m, protected(event(2, 3, base + 1), algorithm)).calls.single().resumptions,
            )
        }
    }

    @Test
    fun updatesAndTerminatorFollowNewActivityAcrossRepeatedResumptions() {
        val m = ended()
        feed(m, event(2, 3, base + 1))
        feed(m, event(2, 4, base + 2, VoiceCallEventKind.UPDATE))
        feed(m, end(2, 5, base + 3))
        feed(m, event(3, 6, base + 4))
        val final = end(3, 7, base + 5, VoiceCallEventReason.TERMINATOR)
        val row = feed(m, final).calls.single()
        assertFalse(row.active)
        assertEquals(final, row.end)
        assertEquals(2, row.resumptions)
        assertEquals(1L, row.identity.activity)
    }

    @Test
    fun manyResumptionsRemainOneBoundedRowAndKeepOriginalTime() {
        val m = DmrCallTimeline()
        feed(m, event(1, 1))
        for (id in 2L..200L) {
            feed(m, end(id - 1, id * 2 - 2, base + id * 10))
            feed(m, event(id, id * 2 - 1, base + id * 10 + 1))
        }
        val row = feed(m, end(200, 400, base + 3000)).calls.single()
        assertEquals(199, row.resumptions)
        assertEquals(base, row.start!!.sample)
    }

    @Test
    fun otherSlotDoesNotInterfereWithContinuation() {
        val m = ended()
        val other = event(3, 3).let { it.copy(call = it.call.copy(slot = 2)) }
        feed(m, other)
        val resume = event(2, 4, base + 1)
        val rows =
            m.accept(VoiceCallEventBatch(listOf(resume), 0, listOf(other, resume)), 2000).calls
        assertEquals(2, rows.size)
        assertEquals(2, rows.count { it.active })
        assertEquals(1, rows.single { it.call.slot == 1 }.resumptions)
    }

    @Test
    fun interveningDifferentCallOnSameSlotPreventsMergingBack() {
        val m = ended()
        val other = event(2, 3, base + 1).let { it.copy(call = it.call.copy(radio = 555)) }
        feed(m, other)
        feed(m, end(2, 4, base + 2).copy(call = other.call))
        assertEquals(3, feed(m, event(3, 5, base + 3)).calls.size)
    }

    @Test
    fun journalLossInvalidatesPendingContinuationEvenInAnEmptyBatch() {
        val m = ended()
        m.accept(VoiceCallEventBatch(emptyList(), 1, emptyList()), 1000)
        val c = event(2, 3, base + 1)
        val rows = m.accept(VoiceCallEventBatch(listOf(c), 1, listOf(c)), 1000).calls
        assertEquals(2, rows.size)
        assertTrue(rows.single { it.identity.activity == 1L }.incomplete)
    }

    @Test
    fun lostEndOrStartCannotBeInventedAsContinuation() {
        val m = DmrCallTimeline()
        feed(m, event(1, 1))
        m.accept(VoiceCallEventBatch(emptyList(), 0, emptyList()), 1000)
        assertEquals(2, feed(m, event(2, 3, base + 1)).calls.size)
    }

    @Test
    fun snapshotRecoveryWithoutStartCannotContinue() {
        val m = DmrCallTimeline()
        val update = event(1, 1, kind = VoiceCallEventKind.UPDATE)
        m.accept(VoiceCallEventBatch(emptyList(), 0, listOf(update)), 1000)
        feed(m, end())
        assertEquals(2, feed(m, event(2, 3, base + 1)).calls.size)
    }

    @Test
    fun mobileUnknownPhysicalSlotCanContinueOnlyWithinTheSameInputForm() {
        fun mobile(e: VoiceCallEvent) =
            e.copy(call = e.call.copy(inputKind = VoiceInputKind.MOBILE, slotKnown = false))
        val m = DmrCallTimeline()
        feed(m, mobile(event(1, 1)))
        feed(m, mobile(end()))
        val row = feed(m, mobile(event(2, 3, base + 1))).calls.single()
        assertEquals(1, row.resumptions)
        assertFalse(row.call.slotKnown)
        assertEquals(VoiceInputKind.MOBILE, row.call.inputKind)
    }

    @Test
    fun duplicateOldSegmentsDoNotResurrectOrDuplicateRows() {
        val m = ended()
        val resume = event(2, 3, base + 1)
        feed(m, resume)
        val row =
            m.accept(VoiceCallEventBatch(listOf(event(1, 1), end()), 0, listOf(resume)), 2000)
                .calls
                .single()
        assertEquals(resume, row.latest)
        assertTrue(row.active)
        assertEquals(1, row.resumptions)
        // Even a late higher-sequence old ending cannot overwrite a continued row.
        assertEquals(
            resume,
            m.accept(VoiceCallEventBatch(listOf(end(seq = 4)), 0, listOf(resume)), 2000)
                .calls
                .single()
                .latest,
        )
    }

    @Test
    fun clearingCompletedHistoryRemovesContinuationCandidate() {
        val m = ended()
        assertTrue(m.clearHistory().calls.isEmpty())
        assertEquals(0, feed(m, event(2, 3, base + 1)).calls.single().resumptions)
    }

    @Test
    fun windowCanBeAdjustedOrDisabledAndRejectsUnboundedValues() {
        assertEquals(2, feed(ended(DmrCallTimeline(0)), event(2, 3, base + 1)).calls.size)
        assertEquals(2, feed(ended(DmrCallTimeline(100)), event(2, 3, base + 200001)).calls.size)
        assertEquals(1, feed(ended(DmrCallTimeline(100)), event(2, 3, base + 200000)).calls.size)
        for (value in listOf(-1L, 60001L, Long.MAX_VALUE)) {
            try {
                DmrCallTimeline(value)
                fail("invalid window")
            } catch (_: IllegalArgumentException) {}
        }
    }

    @Test
    fun hugePositionsCannotOverflowIntoTheWindow() {
        assertEquals(2, feed(ended(), event(2, 3, Long.MAX_VALUE)).calls.size)
        val m = DmrCallTimeline()
        feed(m, event(1, 1, Long.MAX_VALUE - 3000000))
        feed(m, end(sample = Long.MAX_VALUE - 2000000))
        assertEquals(1, feed(m, event(2, 3, Long.MAX_VALUE)).calls.size)
    }

    @Test
    fun resumptionDoesNotCreateANewUnreadCallBadge() {
        val tracker = DmrUnread()
        val m = ended()
        val before = m.accept(VoiceCallEventBatch(emptyList(), 0, emptyList()), 1000)
        assertEquals(1, tracker.update(DmrMessageSnapshot(), before)[0])
        val token = tracker.open(0)
        tracker.close(token)
        assertEquals(0, tracker.update(DmrMessageSnapshot(), feed(m, event(2, 3, base + 1)))[0])
        val end = end(2, 4, base + 2, VoiceCallEventReason.TERMINATOR)
        feed(m, end)
        assertEquals(1, tracker.update(DmrMessageSnapshot(), feed(m, event(3, 5, base + 3)))[0])
    }
}
