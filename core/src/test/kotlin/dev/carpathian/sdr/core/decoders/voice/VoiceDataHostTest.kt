package dev.carpathian.sdr.core.decoders.voice

import dev.carpathian.sdr.core.decoders.IqClock
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.*

class VoiceDataHostTest {
    private val origin = (1L shl 33) + 17
    private val source = VoiceSource(IqClock("rf", "segment", 1024000, 433000000, 1000), 433000000)

    private fun await(check: () -> Boolean) {
        val end = System.nanoTime() + 4_000_000_000L
        while (!check() && System.nanoTime() < end) Thread.sleep(2)
        assertTrue(check(), "worker did not reach expected state")
    }

    private fun message(s: VoiceSource, first: Long, ticket: Long, gen: Long = 1) =
        VoiceDataEvent(
            VoiceDataKind.MESSAGE,
            s,
            ticket,
            1,
            gen,
            VoiceDataPosition(first, 1),
            VoiceDataPosition(first + 1, 2),
            12345,
            54321,
            null,
            1,
            VoiceInputKind.MOBILE,
            true,
            2,
            4,
            VoiceDataFormat.MOTOROLA_TMS,
            VoicePrivacy.CLEAR,
            VoiceDataReason.NONE,
            15,
            text = "Test \uD83D\uDCE1",
        )

    private fun batch(data: List<VoiceDataEvent>, n: Long = 1, gen: Long = 1) =
        VoiceBatch(
            emptyList(),
            emptyList(),
            inputGeneration = gen,
            data = data,
            dataDiagnostics = VoiceDataStats(headers = n, messages = n),
            dataGeneration = 1,
        )

    private fun begin(h: VoiceHost) {
        h.setEnabled(true)
        h.beginSource("rf")
    }

    private fun offer(h: VoiceHost, at: Long) =
        assertTrue(h.offer("rf", h.ticket(), ByteArray(64), 32, at, source))

    @Test
    fun boundedIndependentJournalAndStaleDeliveryAfterReset() {
        val h =
            VoiceHost({ s, _, _ ->
                object : VoiceBackend {
                    var n = 0L

                    override fun process(
                        iq: ByteArray,
                        bytes: Int,
                        first: Long,
                        ticket: Long,
                    ): VoiceBatch {
                        val m = message(s, first, ticket)
                        val call =
                            VoiceCall(
                                1,
                                12345,
                                54321,
                                1,
                                VoicePrivacy.CLEAR,
                                true,
                                revision = ticket,
                                activityId = 1,
                            )
                        return batch(List(64) { m }, ++n)
                            .copy(
                                events =
                                    if (n == 1L)
                                        listOf(
                                            VoiceCallEvent(
                                                VoiceCallEventKind.START,
                                                VoiceCallEventReason.VALIDATED_VOICE,
                                                s,
                                                first,
                                                0,
                                                call,
                                            )
                                        )
                                    else emptyList()
                            )
                    }

                    override fun finish(ticket: Long) {}

                    override fun close() {}
                }
            })
        try {
            begin(h)
            offer(h, origin)
            await { h.snapshot().data.diagnostics.headers == 1L }
            offer(h, origin + 32)
            await { h.snapshot().data.diagnostics.headers == 2L }
            val d = h.drainDataEvents()
            assertEquals(64, d.events.size)
            assertEquals(64, d.lostEvents)
            assertEquals(65, d.events.first().sequence)
            assertEquals(128, d.events.last().sequence)
            assertEquals(1, h.drainCallEvents().events.size)
            assertEquals(0, h.snapshot().callEventDrops)
            val e = d.events.first()
            assertEquals(1, e.first.third)
            assertNull(e.transmittedUtcMillis)
            var count = 0
            assertTrue(h.deliverData(e) { ++count })
            assertEquals(1, count)
            h.clearKey()
            assertFalse(h.deliverData(e) { fail("retired message") })
            assertEquals(2, h.snapshot().data.observedDiagnostics.messages)
            assertEquals(VoiceDataStats(), h.snapshot().data.diagnostics)
            assertEquals(
                VoiceCallEventReason.KEY_CHANGED,
                h.drainCallEvents().events.single().reason,
            )
        } finally {
            h.close()
        }
    }

    @Test
    fun invalidCoordinatesSourcesTicketsGenerationsAndOversizedBatchAreRejected() {
        val h =
            VoiceHost({ s, _, _ ->
                object : VoiceBackend {
                    override fun process(
                        iq: ByteArray,
                        bytes: Int,
                        first: Long,
                        ticket: Long,
                    ): VoiceBatch {
                        val m = message(s, first, ticket)
                        return batch(
                            listOf(
                                m.copy(source = s.copy(channelHz = s.channelHz + 1000)),
                                m.copy(revision = ticket - 1),
                                m.copy(nativeGeneration = 2),
                                m.copy(inputGeneration = 2),
                                m.copy(first = VoiceDataPosition(first - 1)),
                                m.copy(last = VoiceDataPosition(first + 32)),
                            ) + List(70) { m }
                        )
                    }

                    override fun finish(ticket: Long) {}

                    override fun close() {}
                }
            })
        try {
            begin(h)
            offer(h, origin)
            await { h.snapshot().data.diagnostics.headers == 1L }
            val d = h.drainDataEvents()
            assertEquals(58, d.events.size)
            assertEquals(18, d.rejectedEvents)
        } finally {
            h.close()
        }
    }

    @Test
    fun eofPublishesTerminalDataAndCountersExactlyOnceWithoutDrainingCalls() {
        val finishes = AtomicInteger()
        val h =
            VoiceHost({ s, first, ticket ->
                object : VoiceBackend {
                    override fun process(iq: ByteArray, bytes: Int, first: Long, ticket: Long) =
                        batch(emptyList())

                    override fun finishBatch(ticket: Long): VoiceBatch {
                        finishes.incrementAndGet()
                        return batch(listOf(message(s, first, ticket)), 2)
                            .copy(
                                dataDiagnostics =
                                    VoiceDataStats(headers = 2, messages = 1, incomplete = 1)
                            )
                    }

                    override fun finish(ticket: Long) {
                        fail("finishBatch must own EOF")
                    }

                    override fun close() {}
                }
            })
        try {
            begin(h)
            offer(h, origin)
            await { h.snapshot().data.diagnostics.headers == 1L }
            h.endSource("rf", true)
            await { h.control().finished }
            val d = h.drainDataEvents()
            assertEquals(1, d.events.size)
            assertTrue(h.deliverData(d.events.single()) {})
            assertEquals(1, h.snapshot().data.diagnostics.incomplete)
            h.endSource("rf", true)
            Thread.sleep(30)
            assertEquals(1, finishes.get())
            assertTrue(h.drainDataEvents().events.isEmpty())
            assertTrue(h.drainCallEvents().events.isEmpty())
            assertFalse(h.offer("rf", h.ticket(), ByteArray(64), 32, origin + 32, source))
        } finally {
            h.close()
        }
    }

    @Test
    fun blockedPublicationCannotEscapeSourceOrKeyRetirement() {
        for (eof in listOf(false, true)) {
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val h =
                VoiceHost({ s, initial, ticket ->
                    object : VoiceBackend {
                        override fun process(
                            iq: ByteArray,
                            bytes: Int,
                            first: Long,
                            ticket: Long,
                        ): VoiceBatch {
                            if (!eof) {
                                entered.countDown()
                                check(release.await(3, TimeUnit.SECONDS))
                            }
                            return batch(
                                if (eof) emptyList() else listOf(message(s, first, ticket))
                            )
                        }

                        override fun finishBatch(ticket: Long): VoiceBatch {
                            entered.countDown()
                            check(release.await(3, TimeUnit.SECONDS))
                            return batch(listOf(message(s, initial, ticket)), 2)
                        }

                        override fun finish(ticket: Long) {}

                        override fun close() {}
                    }
                })
            try {
                begin(h)
                offer(h, origin)
                if (eof) {
                    await { h.snapshot().data.diagnostics.headers == 1L }
                    h.endSource("rf", true)
                }
                assertTrue(entered.await(3, TimeUnit.SECONDS))
                if (eof) h.beginSource("new")
                else h.loadKey(VoiceKeySpec(0x24, 1, source.channelHz), ByteArray(16))
                release.countDown()
                await { h.snapshot().data.rejectedEvents == 1L }
                assertTrue(h.drainDataEvents().events.isEmpty())
                assertFalse(h.control().finished)
            } finally {
                release.countDown()
                h.close()
            }
        }
    }

    @Test
    fun gapInputFormDisableAndStopClearPendingDataAndReportDiscard() {
        val h =
            VoiceHost({ s, _, _ ->
                object : VoiceBackend {
                    var n = 0L

                    override fun process(
                        iq: ByteArray,
                        bytes: Int,
                        first: Long,
                        ticket: Long,
                    ): VoiceBatch {
                        ++n
                        return batch(listOf(message(s, first, ticket, n)), n, n)
                    }

                    override fun finish(ticket: Long) {}

                    override fun close() {}
                }
            })
        try {
            begin(h)
            offer(h, origin)
            await { h.snapshot().data.queued == 1 }
            offer(h, origin + 32)
            await { h.snapshot().data.diagnostics.headers == 2L }
            assertEquals(1, h.snapshot().data.queued)
            assertEquals(1, h.snapshot().data.discardedEvents)
            offer(h, origin + 100)
            await { h.snapshot().data.queued == 1 }
            assertEquals(1, h.snapshot().gaps)
            assertEquals(2, h.snapshot().data.discardedEvents)
            h.endSource("rf", false)
            assertTrue(h.drainDataEvents().events.isEmpty())
            assertEquals(3, h.snapshot().data.discardedEvents)
            h.setEnabled(false)
            assertEquals(3, h.snapshot().data.observedDiagnostics.headers)
        } finally {
            h.close()
        }
    }

    @Test
    fun shortTextRequiresCorrectFormatAndPacketCrcWithoutInventedIpChecksums() {
        val original = message(source, origin, 1)
        for ((format, dpf, sap) in
            listOf(
                Triple(VoiceDataFormat.ETSI_UDP_TEXT, 2, 3),
                Triple(VoiceDataFormat.BAOFENG_H_SMS, 13, 10),
            )) {
            val e = original.copy(format = format, dpf = dpf, sap = sap, validation = 3)
            assertEquals(3, e.validation)
            assertFailsWith<IllegalArgumentException> { e.copy(validation = 1) }
            assertEquals(15, e.copy(validation = 15).validation)
            assertFailsWith<IllegalArgumentException> {
                e.copy(protection = VoicePrivacy.PROTECTED)
            }
            assertFailsWith<IllegalArgumentException> { e.copy(reason = VoiceDataReason.PROTECTED) }
            assertFailsWith<IllegalArgumentException> { e.copy(dpf = 0) }
            assertFailsWith<IllegalArgumentException> { e.copy(sap = 4) }
            assertFailsWith<IllegalArgumentException> { e.copy(text = "") }
            assertFalse(e.toString().contains("Test"))
        }
        assertEquals(3, original.copy(validation = 3).validation)
        assertFailsWith<IllegalArgumentException> {
            original.copy(format = VoiceDataFormat.UNKNOWN)
        }
    }

    @Test
    fun invalidOrProtectedDataCannotCarryTextAndDiagnosticsDoNotRenderContent() {
        val e = message(source, origin, 1)
        assertFalse(e.toString().contains("Test"))
        assertFailsWith<IllegalArgumentException> { e.copy(protection = VoicePrivacy.PROTECTED) }
        assertFailsWith<IllegalArgumentException> { e.copy(validation = 1) }
        assertFailsWith<IllegalArgumentException> { e.copy(kind = VoiceDataKind.UNSUPPORTED) }
        assertFailsWith<IllegalArgumentException> { e.copy(text = "A".repeat(4097)) }
        assertFailsWith<IllegalArgumentException> { e.copy(last = VoiceDataPosition(origin - 1)) }
        assertNull(
            e.copy(
                    kind = VoiceDataKind.UNSUPPORTED,
                    protection = VoicePrivacy.PROTECTED,
                    text = null,
                )
                .text
        )
    }

    @Test
    fun obsoleteNmeaSettingDoesNotInvalidateDelivery() {
        VoiceHost({ s, _, _ ->
                object : VoiceBackend {
                    override fun process(iq: ByteArray, bytes: Int, first: Long, ticket: Long) =
                        batch(listOf(message(s, first, ticket)))

                    override fun finish(ticket: Long) {}

                    override fun close() {}
                }
            })
            .use { h ->
                begin(h)
                offer(h, origin)
                await { h.snapshot().data.queued > 0 }
                val old = h.drainDataEvents().events.single()
                val ticket = h.ticket()
                h.setOptions(h.options().copy(allowInvalidNmeaChecksum = true))
                assertEquals(ticket, h.ticket())
                assertTrue(h.deliverData(old) {})
                assertFalse(h.options().allowInvalidNmeaChecksum)
                offer(h, origin + 32)
                await { h.snapshot().data.queued > 0 }
                h.setOptions(h.options().copy(allowInvalidNmeaChecksum = false))
                assertEquals(ticket, h.ticket())
                assertEquals(1, h.drainDataEvents().events.size)
            }
    }

    @Test
    fun reviewIsOptInBoundedAndNeverVerified() {
        val h =
            VoiceHost({ s, _, _ ->
                object : VoiceBackend {
                    var n = 0L

                    override fun process(
                        iq: ByteArray,
                        bytes: Int,
                        first: Long,
                        ticket: Long,
                    ): VoiceBatch {
                        val f =
                            VoiceUnverifiedFrame(
                                s,
                                ticket,
                                1,
                                1,
                                VoiceDataPosition(first),
                                VoiceDataPosition(first + 1),
                                VoiceFailedCheck.PACKET_CRC,
                                1,
                                3,
                                12345,
                                54321,
                                7,
                                byteArrayOf(0, 1, 2),
                            )
                        return batch(emptyList(), ++n).copy(unverified = List(32) { f })
                    }

                    override fun finish(ticket: Long) {}

                    override fun close() {}
                }
            })
        try {
            begin(h)
            offer(h, origin)
            await { h.snapshot().data.diagnostics.headers == 1L }
            assertTrue(h.drainUnverifiedFrames().isEmpty())
            val revision = h.ticket()
            val audioEpoch = h.snapshot().audioEpoch
            h.setOptions(h.options().copy(showUnverifiedFrames = true))
            assertEquals(revision, h.ticket())
            assertEquals(audioEpoch, h.snapshot().audioEpoch)
            for (n in 2L..4L) {
                offer(h, origin + (n - 1) * 32)
                await { h.snapshot().data.diagnostics.headers == n }
            }
            val review = h.drainUnverifiedFrames()
            assertEquals(64, review.size)
            assertTrue(h.drainDataEvents().events.isEmpty())
            assertTrue(h.drainCallEvents().events.isEmpty())
            assertTrue(h.deliverUnverified(review.first()) {})
            h.setOptions(h.options().copy(showUnverifiedFrames = false))
            assertFalse(h.deliverUnverified(review.first()) {})
            h.setOptions(h.options().copy(showUnverifiedFrames = true))
            assertFalse(h.deliverUnverified(review.first()) {})
            assertEquals(revision, h.ticket())
            assertEquals(audioEpoch, h.snapshot().audioEpoch)
            offer(h, origin + 128)
            await { h.snapshot().data.diagnostics.headers == 5L }
            val held = h.drainUnverifiedFrames().first()
            h.beginSource("new-source")
            assertFalse(h.deliverUnverified(held) {})
        } finally {
            h.close()
        }
    }

    @Test
    fun reviewBytesAreOwnedAndPreviewHasNoVerifiedAdmission() {
        val bytes = byteArrayOf(0, 1, -1)
        val f =
            VoiceUnverifiedFrame(
                source,
                1,
                1,
                1,
                VoiceDataPosition(0),
                VoiceDataPosition(1),
                VoiceFailedCheck.FEC,
                null,
                null,
                null,
                null,
                6,
                bytes,
            )
        bytes.fill(0)
        assertEquals("0001ff", f.rawHex())
        f.copyRaw().fill(0)
        assertEquals("0001ff", f.rawHex())
        val text = "41.0000,-8.0000"
        assertNull(DmrReceivedCoordinates.parse(text, 0))
        val preview = assertNotNull(DmrReceivedCoordinates.previewUnverified(text.toByteArray()))
        assertEquals(41.0, preview.latitude)
        assertEquals(-8.0, preview.longitude)
        val sms =
            byteArrayOf(0, 0) + text.toByteArray(Charsets.UTF_16LE) + byteArrayOf(0, 0, -1, 2, 3, 4)
        assertEquals(preview, DmrReceivedCoordinates.previewUnverified(sms))
        assertNull(DmrReceivedCoordinates.previewUnverified("91.0000,8.0000".toByteArray()))
    }

    @Test
    fun reviewGapRetuneKeyAndEofCurrency() {
        val processed = AtomicInteger()
        val h =
            VoiceHost({ s, _, _ ->
                object : VoiceBackend {
                    override fun configureKey(algorithm: Int, keyId: Int, key: ByteArray) {}

                    override fun process(
                        iq: ByteArray,
                        bytes: Int,
                        first: Long,
                        ticket: Long,
                    ): VoiceBatch {
                        val f =
                            VoiceUnverifiedFrame(
                                s,
                                ticket,
                                1,
                                1,
                                VoiceDataPosition(first),
                                VoiceDataPosition(first + 1),
                                VoiceFailedCheck.PACKET_CRC,
                                1,
                                3,
                                1,
                                2,
                                7,
                                byteArrayOf(1),
                            )
                        return batch(emptyList(), processed.incrementAndGet().toLong())
                            .copy(unverified = listOf(f))
                    }

                    override fun finish(ticket: Long) {}

                    override fun close() {}
                }
            })
        fun feed(input: VoiceSource, at: Long, expected: Long): VoiceUnverifiedFrame {
            assertTrue(h.offer("rf", h.ticket(), ByteArray(64), 32, at, input))
            await { h.snapshot().data.diagnostics.headers == expected }
            return h.drainUnverifiedFrames().single()
        }
        try {
            begin(h)
            h.setOptions(h.options().copy(showUnverifiedFrames = true))
            val first = feed(source, origin, 1)
            val afterGap = feed(source, origin + 64, 2)
            assertFalse(h.deliverUnverified(first) {})
            val retuned = source.copy(channelHz = source.channelHz + 1000)
            val afterRetune = feed(retuned, origin + 96, 3)
            assertFalse(h.deliverUnverified(afterGap) {})
            h.endSource("rf", true)
            await { h.control().finished }
            assertTrue(h.deliverUnverified(afterRetune) {})
            assertTrue(h.drainUnverifiedFrames().isEmpty())
            assertTrue(h.drainDataEvents().events.isEmpty())
            h.loadKey(VoiceKeySpec(VoiceKeySpec.ARC4, 1, retuned.channelHz), ByteArray(5))
            assertFalse(h.deliverUnverified(afterRetune) {})
            h.beginSource("rf")
            val current = feed(retuned, origin + 128, 4)
            h.beginSource("replacement")
            assertFalse(h.deliverUnverified(current) {})
        } finally {
            h.close()
        }
    }

    @Test
    fun inputOverflowRetiresHeldAndInFlightReview() {
        val pause = java.util.concurrent.atomic.AtomicBoolean(false)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val h =
            VoiceHost(
                { s, _, _ ->
                    object : VoiceBackend {
                        var n = 0L

                        override fun process(
                            iq: ByteArray,
                            bytes: Int,
                            first: Long,
                            ticket: Long,
                        ): VoiceBatch {
                            val f =
                                VoiceUnverifiedFrame(
                                    s,
                                    ticket,
                                    1,
                                    1,
                                    VoiceDataPosition(first),
                                    VoiceDataPosition(first + 1),
                                    VoiceFailedCheck.FEC,
                                    1,
                                    3,
                                    null,
                                    null,
                                    6,
                                    byteArrayOf(1),
                                )
                            return batch(emptyList(), ++n).copy(unverified = listOf(f))
                        }

                        override fun finish(ticket: Long) {}

                        override fun close() {}
                    }
                },
                beforePublish = {
                    if (pause.get()) {
                        entered.countDown()
                        check(release.await(4, TimeUnit.SECONDS))
                    }
                },
            )
        try {
            begin(h)
            h.setOptions(h.options().copy(showUnverifiedFrames = true))
            offer(h, origin)
            await { h.snapshot().data.diagnostics.headers == 1L }
            val held = h.drainUnverifiedFrames().single()
            pause.set(true)
            offer(h, origin + 32)
            assertTrue(entered.await(4, TimeUnit.SECONDS))
            var overflowed = false
            for (i in 2..VoiceHost.CAPACITY + 2) {
                h.offer("rf", h.ticket(), ByteArray(64), 32, origin + i * 32, source)
                if (h.snapshot().overflow > 0) {
                    overflowed = true
                    break
                }
            }
            assertTrue(overflowed && h.snapshot().overflow > 0)
            assertFalse(h.deliverUnverified(held) {})
            h.endSource("rf", false)
            pause.set(false)
            release.countDown()
            await { h.snapshot().queued == 0 }
            assertTrue(h.drainUnverifiedFrames().isEmpty())
        } finally {
            pause.set(false)
            release.countDown()
            h.close()
        }
    }
}
