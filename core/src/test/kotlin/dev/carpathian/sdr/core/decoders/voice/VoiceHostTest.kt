package dev.carpathian.sdr.core.decoders.voice

import dev.carpathian.sdr.core.decoders.IqClock
import dev.carpathian.sdr.core.decoders.IqWorkerRuntime
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.*

class VoiceHostTest {
    private val source = VoiceSource(IqClock("rf", "segment", 1024000, 433000000), 433000000)

    private fun waitFor(test: () -> Boolean) {
        val end = System.nanoTime() + 3_000_000_000
        while (!test() && System.nanoTime() < end) Thread.sleep(2)
        assertTrue(test(), "worker did not reach expected state")
    }

    private fun frame(s: VoiceSource, first: Long, slot: Int, ticket: Long) =
        VoiceFrame(
            s,
            first,
            0,
            VoiceCall(slot, 123L + slot, 91L, 4, VoicePrivacy.CLEAR, true, 1, ticket),
            0,
            ShortArray(160) { slot.toShort() },
        )

    private fun host(
        make: (VoiceSource, Long, Long) -> VoiceBatch,
        hook: (() -> Unit)? = null,
        runtime: IqWorkerRuntime = object : IqWorkerRuntime {},
        externalCodec: ExternalSpeechCodec? = null,
    ) =
        VoiceHost(
            { s, _, _ ->
                object : VoiceBackend {
                    override fun process(iq: ByteArray, bytes: Int, first: Long, ticket: Long) =
                        make(s, first, ticket)

                    override fun finish(ticket: Long) {}

                    override fun close() {}
                }
            },
            runtime,
            hook,
            externalCodec,
        )

    private fun begin(h: VoiceHost) {
        h.setEnabled(true)
        h.beginSource("rf")
    }

    private fun offer(h: VoiceHost, first: Long, count: Int = 16384) =
        h.offer("rf", h.ticket(), ByteArray(count * 2), count, first, source)

    @Test
    fun externalProviderRetirementRejectsPreviouslyQueuedAndInFlightPcm() {
        val codec =
            object : ExternalSpeechCodec {
                override var generation = 1L
                override val available = true

                override fun process(fields: LongArray, bits: ByteArray): LongArray? = null
            }
        host(
                { s, first, ticket ->
                    val f = frame(s, first, 1, ticket)
                    VoiceBatch(
                        listOf(
                            VoiceFrame(
                                s,
                                first,
                                0,
                                f.call,
                                0,
                                f.copyPcm(),
                                externalGeneration = codec.generation,
                            )
                        ),
                        emptyList(),
                    )
                },
                externalCodec = codec,
            )
            .use { h ->
                begin(h)
                assertTrue(offer(h, 0))
                waitFor { h.hasAudio() }
                val pending = assertNotNull(h.pollAudio())
                codec.generation++
                assertFalse(h.deliver(pending) { fail("retired provider PCM delivered") })
                h.control()
                assertTrue(offer(h, 16384))
                waitFor { h.hasAudio() }
                assertTrue(h.deliver(assertNotNull(h.pollAudio())) {})
            }
    }

    @Test
    fun rawEncodingAdapterUsesTheSharedSourceRateContractAndEof() {
        for (rate in listOf(1024000, 2048000, 2000000, 5120000)) {
            val input = VoiceSource(IqClock("rf", "segment", rate, 433000000), 433000000)
            host({ s, first, ticket ->
                    VoiceBatch(listOf(frame(s, first, 1, ticket)), emptyList(), VoiceDecoderStats())
                })
                .use { h ->
                    begin(h)
                    assertTrue(h.offer("rf", h.ticket(), ByteArray(8192), 4096, 0, input))
                    waitFor { h.snapshot().nextComplexSample == 4096L }
                    h.endSource("rf", true)
                    waitFor { h.control().finished }
                    assertNull(h.control().failure)
                    assertFalse(h.offer("rf", h.ticket(), ByteArray(2), 1, 4096, input))
                }
        }
    }

    @Test
    fun stoppedSourceRetainsPublishedCountersWithoutRetainingAudioOrDoubleCounting() {
        val h =
            VoiceHost({ src, _, _ ->
                object : VoiceBackend {
                    var blocks = 0L

                    override fun process(
                        iq: ByteArray,
                        bytes: Int,
                        first: Long,
                        ticket: Long,
                    ): VoiceBatch {
                        ++blocks
                        return VoiceBatch(
                            listOf(frame(src, first, 1, ticket)),
                            emptyList(),
                            VoiceDecoderStats(
                                received = blocks * 3,
                                emitted = blocks,
                                suppressed = blocks * 2,
                                signalingFailures = blocks,
                            ),
                        )
                    }

                    override fun finish(ticket: Long) {}

                    override fun close() {}
                }
            })
        try {
            begin(h)
            assertTrue(offer(h, 0))
            waitFor { h.snapshot().diagnostics.received == 3L }
            val taken = assertNotNull(h.pollAudio())
            assertTrue(offer(h, 16384))
            waitFor { h.snapshot().diagnostics.received == 6L }
            assertEquals(6, h.snapshot().observedDiagnostics.received)
            h.endSource("rf", false)
            var state = h.snapshot()
            assertNull(state.source)
            assertNull(state.nextComplexSample)
            assertEquals(VoiceDecoderStats(), state.diagnostics)
            assertEquals(6, state.observedDiagnostics.received)
            assertEquals(2, state.observedDiagnostics.emitted)
            assertEquals(4, state.observedDiagnostics.suppressed)
            val retired = assertNotNull(state.retiredSegment)
            assertEquals(source, retired.source)
            assertEquals(32768, retired.observedThroughComplexSample)
            assertEquals("Source stopped", retired.reason)
            assertTrue(state.slots.isEmpty())
            assertFalse(h.hasAudio())
            assertFalse(h.deliver(taken) { fail("retired speech escaped") })
            h.invalidate("Stopped")
            h.setEnabled(false)
            h.setEnabled(true)
            assertEquals(retired, h.snapshot().retiredSegment)
            assertEquals(6, h.snapshot().observedDiagnostics.received)
            h.beginSource("rf")
            assertTrue(offer(h, 0))
            waitFor { h.snapshot().diagnostics.received == 3L }
            assertEquals(9, h.snapshot().observedDiagnostics.received)
            h.endSource("rf", false)
            state = h.snapshot()
            assertEquals(9, state.observedDiagnostics.received)
            assertEquals(3, state.retiredSegment?.diagnostics?.received)
            assertEquals(16384, state.retiredSegment?.observedThroughComplexSample)
            assertEquals(0, state.discardedIqBlocks)
        } finally {
            h.close()
        }
        assertEquals(9, h.snapshot().observedDiagnostics.received)
    }

    @Test
    fun failedBlockRetiresOnlyAlreadyPublishedEvidence() {
        val calls = AtomicLong()
        val h =
            host({ s, first, ticket ->
                if (calls.incrementAndGet() > 1) error("controlled failure")
                VoiceBatch(
                    listOf(frame(s, first, 1, ticket)),
                    emptyList(),
                    VoiceDecoderStats(received = 3, emitted = 1),
                )
            })
        try {
            begin(h)
            assertTrue(offer(h, 0))
            waitFor { h.snapshot().diagnostics.received == 3L }
            assertTrue(offer(h, 16384))
            waitFor { h.snapshot().failure != null }
            val state = h.snapshot()
            assertEquals(3, state.observedDiagnostics.received)
            assertEquals(16384, state.retiredSegment?.observedThroughComplexSample)
            assertEquals(VoiceDecoderStats(), state.diagnostics)
            assertEquals(1, state.discardedIqBlocks)
            assertEquals(16384, state.discardedIqComplex)
            assertFalse(h.hasAudio())
        } finally {
            h.close()
        }
    }

    @Test
    fun ordinaryMobileRequiresAutoAndModeChangeInvalidatesTakenSpeech() {
        val direct = AtomicBoolean(false)
        val h =
            host({ s, first, ticket ->
                val f = frame(s, first, 1, ticket)
                val call =
                    f.call.copy(
                        inputKind =
                            if (direct.get()) VoiceInputKind.DIRECT else VoiceInputKind.MOBILE,
                        slotKnown = direct.get(),
                    )
                VoiceBatch(
                    listOf(VoiceFrame(s, first, 0, call, 0, ShortArray(160))),
                    listOf(call),
                    inputGeneration = if (direct.get()) 1 else 0,
                )
            })
        try {
            begin(h)
            h.setOptions(VoiceOptions(slot = 1))
            assertTrue(offer(h, 0))
            waitFor { h.snapshot().slots.isNotEmpty() }
            assertNull(h.pollAudio())
            assertFalse(h.snapshot().slots.first().slotKnown)
            h.setOptions(VoiceOptions())
            assertTrue(offer(h, 16384))
            waitFor { h.hasAudio() }
            val old = assertNotNull(h.pollAudio())
            assertEquals(VoiceInputKind.MOBILE, old.frame.call.inputKind)
            assertTrue(h.snapshot().status.contains("slot unknown"))
            direct.set(true)
            assertTrue(offer(h, 32768))
            waitFor { h.hasAudio() }
            assertFalse(h.deliver(old) { fail("old input form escaped") })
            val next = assertNotNull(h.pollAudio())
            assertTrue(next.frame.call.slotKnown)
            assertEquals(VoiceInputKind.DIRECT, next.frame.call.inputKind)
            assertTrue(h.snapshot().status.contains("Direct"))
        } finally {
            h.close()
        }
    }

    @Test
    fun privacyOverrideIsExplicitFilteredEphemeralAndEpochGated() {
        val h =
            host({ s, first, t ->
                val call = VoiceCall(1, 124, 91, 4, VoicePrivacy.PROTECTED, true, 1, t)
                VoiceBatch(
                    listOf(
                        VoiceFrame(s, first, 0, call, 0, ShortArray(160), privacyOverride = true)
                    ),
                    listOf(call),
                )
            })
        try {
            begin(h)
            assertFalse(h.options().ignorePrivacyMute)
            assertTrue(offer(h, 0))
            waitFor { h.snapshot().stale > 0 }
            assertNull(h.pollAudio())
            h.setOptions(VoiceOptions(ignorePrivacyMute = true, target = 92))
            assertTrue(offer(h, 16384))
            waitFor { h.snapshot().slots.isNotEmpty() }
            assertNull(h.pollAudio()) // destination gate remains effective
            h.setOptions(VoiceOptions(ignorePrivacyMute = true))
            assertTrue(offer(h, 32768))
            waitFor { h.hasAudio() }
            val delivery = assertNotNull(h.pollAudio())
            assertEquals(VoicePrivacy.PROTECTED, delivery.frame.call.privacy)
            assertTrue(delivery.frame.privacyOverride)
            assertTrue(h.snapshot().history.isEmpty()) // never label protected calls clear
            h.setOptions(VoiceOptions())
            assertFalse(h.deliver(delivery) { fail("stale override escaped") })
            h.setOptions(VoiceOptions(ignorePrivacyMute = true))
            h.setEnabled(false)
            assertFalse(h.options().ignorePrivacyMute)
            h.setOptions(VoiceOptions(ignorePrivacyMute = true))
            assertFalse(h.options().ignorePrivacyMute)
            h.setEnabled(true)
            h.setOptions(VoiceOptions(ignorePrivacyMute = true))
            h.beginSource("rf")
            assertFalse(h.options().ignorePrivacyMute)
            h.setOptions(VoiceOptions(ignorePrivacyMute = true))
            h.endSource("rf", natural = true)
            assertFalse(h.options().ignorePrivacyMute)
        } finally {
            h.close()
        }
    }

    @Test
    fun ownedAudioAutoHoldsOneSlotAndManualSwitchFlushes() {
        val h =
            host({ s, first, t ->
                VoiceBatch(listOf(frame(s, first, 1, t), frame(s, first + 10, 2, t)), emptyList())
            })
        try {
            begin(h)
            assertTrue(offer(h, 0))
            waitFor { h.snapshot().history.size == 2 }
            val old = assertNotNull(h.pollAudio())
            assertEquals(1, old.frame.call.slot)
            val pcm = old.frame.copyPcm()
            pcm[0] = 99
            assertEquals(1, old.frame.copyPcm()[0].toInt())
            h.setOptions(VoiceOptions(slot = 2))
            assertFalse(h.deliver(old) { fail("stale audio escaped") })
            assertTrue(offer(h, 16384))
            waitFor { h.snapshot().accepted == 2L && h.hasAudio() }
            assertEquals(2, assertNotNull(h.pollAudio()).frame.call.slot)
        } finally {
            h.close()
        }
    }

    @Test
    fun blockedWorkerOverflowResetsAndRejectsLatePublication() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val once = AtomicBoolean()
        val h =
            host(
                { s, first, t -> VoiceBatch(listOf(frame(s, first, 1, t)), emptyList()) },
                {
                    if (once.compareAndSet(false, true)) {
                        entered.countDown()
                        release.await(2, TimeUnit.SECONDS)
                    }
                },
            )
        try {
            begin(h)
            assertTrue(offer(h, 0))
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            for (n in 1..9) assertTrue(offer(h, n * 16384L))
            assertEquals(1, h.snapshot().overflow)
            assertTrue(h.snapshot().queued <= 8)
            release.countDown()
            waitFor { h.snapshot().stale > 0 && h.snapshot().discardedIqBlocks == 9L }
            assertEquals(9 * 16384L, h.snapshot().discardedIqComplex)
            assertTrue(h.snapshot().highWater <= 8)
            val output = h.pollAudio()
            if (output != null) assertTrue(output.frame.sample >= 9 * 16384)
        } finally {
            release.countDown()
            h.close()
        }
    }

    @Test
    fun sourceReplacementAndStopRejectInflightBatches() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val h =
            host(
                { s, f, t ->
                    VoiceBatch(
                        listOf(frame(s, f, 1, t)),
                        emptyList(),
                        VoiceDecoderStats(received = 99),
                    )
                },
                {
                    entered.countDown()
                    release.await(2, TimeUnit.SECONDS)
                },
            )
        try {
            begin(h)
            offer(h, 0)
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            val ticket = h.ticket()
            h.beginSource("new")
            h.setEnabled(false)
            release.countDown()
            waitFor { h.snapshot().stale > 0 }
            assertNull(h.pollAudio())
            assertEquals(VoiceDecoderStats(), h.snapshot().observedDiagnostics)
            assertNull(h.snapshot().retiredSegment)
            assertEquals(1, h.snapshot().discardedIqBlocks)
            assertFalse(h.offer("rf", ticket, ByteArray(2), 1, 0, source))
        } finally {
            release.countDown()
            h.close()
        }
    }

    @Test
    fun naturalEofDrainsAndSpeechHasBoundedAge() {
        val now = AtomicLong(1000)
        val runtime =
            object : IqWorkerRuntime {
                override fun now() = now.get()
            }
        val h =
            host(
                { s, f, t -> VoiceBatch(listOf(frame(s, f, 1, t)), emptyList()) },
                runtime = runtime,
            )
        try {
            begin(h)
            offer(h, 0)
            h.endSource("rf", true)
            waitFor { h.snapshot().finished }
            assertTrue(h.hasAudio())
            now.addAndGet(600_000_000)
            assertNull(h.pollAudio())
            assertEquals(1, h.snapshot().audioDrops)
            assertFalse(offer(h, 16384))
        } finally {
            h.close()
        }
    }

    @Test
    fun staleMetadataExpiresWithoutReappearing() {
        val count = AtomicLong()
        val call = VoiceCall(1, 124, 91, 4, VoicePrivacy.CLEAR, true, 1)
        val h =
            host({ s, f, t ->
                val n = count.incrementAndGet()
                VoiceBatch(if (n == 1L) listOf(frame(s, f, 1, t)) else emptyList(), listOf(call))
            })
        try {
            begin(h)
            for (n in 0..70) {
                assertTrue(offer(h, n * 16384L))
                waitFor { count.get() > n && h.snapshot().queued == 0 }
                Thread.sleep(1)
            }
            waitFor { h.snapshot().slots.firstOrNull()?.radio == null }
            assertTrue(offer(h, 71 * 16384L))
            Thread.sleep(30)
            assertNull(h.snapshot().slots.first().radio)
        } finally {
            h.close()
        }
    }

    @Test
    fun failuresStayLocalAndFiltersDoNotEraseHistory() {
        val h = host({ s, f, t -> VoiceBatch(listOf(frame(s, f, 1, t)), emptyList()) })
        try {
            begin(h)
            h.setOptions(VoiceOptions(color = 5))
            offer(h, 0)
            waitFor { h.snapshot().history.isNotEmpty() }
            assertNull(h.pollAudio())
            assertTrue(h.isEnabled())
        } finally {
            h.close()
        }
        val failed = host({ _, _, _ -> error("test decoder failure") })
        try {
            begin(failed)
            offer(failed, 0)
            waitFor { failed.snapshot().failure != null }
            assertNull(failed.pollAudio())
        } finally {
            failed.close()
        }
    }

    @Test
    fun speechQueueIsBoundedAndProtectedStatusFlushesIt() {
        val calls = AtomicLong()
        val h =
            host({ s, f, t ->
                if (calls.incrementAndGet() == 1L)
                    VoiceBatch((0..35).map { frame(s, f + it, 1, t) }, emptyList())
                else
                    VoiceBatch(
                        emptyList(),
                        listOf(VoiceCall(1, 124, 91, 4, VoicePrivacy.PROTECTED, true, 2)),
                    )
            })
        try {
            begin(h)
            offer(h, 0)
            waitFor { h.hasAudio() }
            assertEquals(18, h.snapshot().audioDrops)
            val pending = assertNotNull(h.pollAudio())
            offer(h, 16384)
            waitFor { h.snapshot().slots.firstOrNull()?.privacy == VoicePrivacy.PROTECTED }
            assertFalse(h.hasAudio())
            assertFalse(h.deliver(pending) { fail("protected transition leaked old speech") })
        } finally {
            h.close()
        }
    }

    @Test
    fun diagnosticsBelongToAcceptedDecoderRevision() {
        val stats =
            VoiceDecoderStats(received = 18, suppressed = 3, emitted = 15, signalingFailures = 2)
        val h = host({ _, _, _ -> VoiceBatch(emptyList(), emptyList(), stats) })
        try {
            begin(h)
            offer(h, 0)
            waitFor { h.snapshot().diagnostics.received == 18L }
            assertEquals(stats, h.snapshot().diagnostics)
            h.invalidate("Retuned")
            assertEquals(VoiceDecoderStats(), h.snapshot().diagnostics)
        } finally {
            h.close()
        }
    }

    @Test
    fun aesKeyIsSessionScopedCopiedAndNeverPartOfOptionsOrSnapshot() {
        val configured = java.util.concurrent.atomic.AtomicReference<ByteArray?>()
        val h =
            VoiceHost({ s, _, _ ->
                object : VoiceBackend {
                    override fun configureAes(keyId: Int, key: ByteArray) {
                        assertEquals(7, keyId)
                        configured.set(key.copyOf())
                    }

                    override fun process(
                        iq: ByteArray,
                        bytes: Int,
                        first: Long,
                        ticket: Long,
                    ): VoiceBatch {
                        val call =
                            VoiceCall(
                                1,
                                124,
                                91,
                                4,
                                VoicePrivacy.PROTECTED,
                                true,
                                1,
                                ticket,
                                decrypted = true,
                                keyId = 7,
                            )
                        return VoiceBatch(
                            listOf(VoiceFrame(s, first, 0, call, 0, ShortArray(160))),
                            listOf(call),
                        )
                    }

                    override fun finish(ticket: Long) {}

                    override fun close() {}
                }
            })
        try {
            begin(h)
            offer(h, 0)
            waitFor { h.snapshot().stale > 0 }
            assertNull(h.pollAudio())
            val bytes = ByteArray(32) { it.toByte() }
            h.setAesKey(source.channelHz, 7, bytes)
            bytes.fill(0)
            offer(h, 16384)
            waitFor { h.hasAudio() }
            assertContentEquals(ByteArray(32) { it.toByte() }, configured.get())
            assertEquals(7, h.snapshot().aesKeyId)
            assertEquals(source.channelHz, h.snapshot().aesChannelHz)
            val delivery = assertNotNull(h.pollAudio())
            assertTrue(delivery.frame.call.decrypted)
            assertEquals(VoicePrivacy.PROTECTED, delivery.frame.call.privacy)
            assertFalse(delivery.frame.privacyOverride)
            assertTrue(h.snapshot().history.single().decrypted)
            h.clearAesKey()
            assertNull(h.snapshot().aesKeyId)
            assertFalse(h.deliver(delivery) { fail("removed key released queued speech") })
            h.setAesKey(source.channelHz, 7, ByteArray(32))
            h.setEnabled(false)
            assertNull(h.snapshot().aesKeyId)
        } finally {
            h.close()
        }
    }

    @Test
    fun aesAudioSurvivesIqBlocksBetweenSpeechFramesButRetuneClearsKey() {
        val h =
            host({ s, first, ticket ->
                val c =
                    VoiceCall(
                        1,
                        124,
                        91,
                        4,
                        VoicePrivacy.PROTECTED,
                        true,
                        1,
                        ticket,
                        decrypted = true,
                        keyId = 7,
                    )
                VoiceBatch(
                    if (first == 0L) listOf(VoiceFrame(s, first, 0, c, 0, ShortArray(160)))
                    else emptyList(),
                    listOf(c),
                )
            })
        try {
            begin(h)
            h.setAesKey(source.channelHz, 7, ByteArray(32))
            offer(h, 0)
            waitFor { h.hasAudio() }
            val epoch = h.control().audioEpoch
            offer(h, 16384)
            waitFor { h.snapshot().inputNanos >= 32_000_000 }
            assertEquals(epoch, h.control().audioEpoch)
            assertNotNull(h.pollAudio())
            val moved = source.copy(channelHz = source.channelHz + 12500)
            h.offer("rf", h.ticket(), ByteArray(32768), 16384, 32768, moved)
            assertNull(h.snapshot().aesKeyId)
            assertNull(h.pollAudio())
        } finally {
            h.close()
        }
    }

    @Test
    fun aesRemovalDuringNativeWorkCannotPublishStalePlaintext() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val h =
            host(
                { s, first, ticket ->
                    val c =
                        VoiceCall(
                            1,
                            124,
                            91,
                            4,
                            VoicePrivacy.PROTECTED,
                            true,
                            1,
                            ticket,
                            decrypted = true,
                            keyId = 7,
                        )
                    VoiceBatch(listOf(VoiceFrame(s, first, 0, c, 0, ShortArray(160))), listOf(c))
                },
                {
                    entered.countDown()
                    release.await(3, TimeUnit.SECONDS)
                },
            )
        try {
            begin(h)
            h.setAesKey(source.channelHz, 7, ByteArray(32))
            offer(h, 0)
            assertTrue(entered.await(3, TimeUnit.SECONDS))
            h.clearAesKey()
            release.countDown()
            waitFor { h.snapshot().stale > 0 }
            assertNull(h.pollAudio())
            assertTrue(h.snapshot().history.isEmpty())
        } finally {
            release.countDown()
            h.close()
        }
    }

    private fun event(
        s: VoiceSource,
        at: Long,
        ticket: Long,
        kind: VoiceCallEventKind = VoiceCallEventKind.START,
        id: Long = 1,
        slot: Int = 1,
    ) =
        VoiceCallEvent(
            kind,
            VoiceCallEventReason.VALIDATED_VOICE,
            s,
            at,
            2,
            VoiceCall(
                slot,
                124,
                91,
                4,
                VoicePrivacy.PROTECTED,
                true,
                revision = ticket,
                activityId = id,
            ),
        )

    @Test
    fun protectedEventsDoNotNeedKeyAudioOrSelectedSlotAndStopRetainsEnd() {
        val h =
            host({ s, first, ticket ->
                VoiceBatch(emptyList(), emptyList(), events = listOf(event(s, first, ticket)))
            })
        try {
            begin(h)
            h.setOptions(VoiceOptions(slot = 2, color = 9, target = 999))
            offer(h, 0)
            waitFor { h.snapshot().inputNanos > 0 }
            val start = h.drainCallEvents()
            assertEquals(VoiceCallEventKind.START, start.events.single().kind)
            assertEquals(VoicePrivacy.PROTECTED, start.events.single().call.privacy)
            assertEquals(2, start.events.single().third)
            assertFalse(h.hasAudio())
            assertEquals(1, start.active.size)
            h.endSource("rf", false)
            val end = h.drainCallEvents()
            assertEquals(VoiceCallEventReason.SOURCE_STOPPED, end.events.single().reason)
            assertEquals(16384, end.events.single().sample)
            assertTrue(end.events.single().boundaryExclusive)
            assertEquals(start.events.single().call, end.events.single().call)
            assertTrue(end.active.isEmpty())
            assertTrue(h.drainCallEvents().events.isEmpty())
        } finally {
            h.close()
        }
    }

    @Test
    fun keyReplacementAndUnsupportedSelectionRetireAudioAndEventsWithoutSecrets() {
        val secret = ByteArray(32) { (it + 30).toByte() }
        val h =
            host({ s, first, ticket ->
                val c =
                    event(s, first, ticket)
                        .call
                        .copy(decrypted = true, keyId = 7, algorithm = VoiceKeySpec.AES_256)
                VoiceBatch(
                    listOf(VoiceFrame(s, first, 0, c, 0, ShortArray(160))),
                    emptyList(),
                    events = listOf(event(s, first, ticket)),
                )
            })
        try {
            val spec = VoiceKeySpec(0x25, 7, source.channelHz)
            assertEquals(
                VoiceKeyLoadState.LOADED,
                h.loadKey(spec, secret).state,
            ) // manager may load before enable
            begin(h)
            offer(h, 0)
            waitFor { h.hasAudio() }
            val delivery = assertNotNull(h.pollAudio())
            h.drainCallEvents()
            assertEquals(
                VoiceKeyLoadState.UNSUPPORTED_ALGORITHM,
                h.loadKey(spec.copy(algorithm = 0x26), secret).state,
            )
            assertNull(h.snapshot().aesKeyId)
            assertFalse(h.deliver(delivery) { fail("stale key audio") })
            assertEquals(
                VoiceCallEventReason.KEY_CHANGED,
                h.drainCallEvents().events.single().reason,
            )
            assertEquals(VoiceKeyLoadState.UNSUPPORTED_ALGORITHM, h.snapshot().keyStatus.state)
            assertFalse(h.options().ignorePrivacyMute)
            assertEquals(VoiceKeyLoadState.INVALID_ARGUMENT, h.loadKey(spec, ByteArray(31)).state)
            h.clearKey()
            assertEquals(VoiceKeyLoadState.EMPTY, h.keyStatus().state)
            assertContentEquals(ByteArray(32) { (it + 30).toByte() }, secret)
        } finally {
            h.close()
            secret.fill(0)
        }
    }

    @Test
    fun inFlightOldCallStartCannotPublishAfterKeyChange() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val h =
            host(
                { s, first, ticket ->
                    VoiceBatch(emptyList(), emptyList(), events = listOf(event(s, first, ticket)))
                },
                {
                    entered.countDown()
                    release.await(3, TimeUnit.SECONDS)
                },
            )
        try {
            begin(h)
            offer(h, 0)
            assertTrue(entered.await(3, TimeUnit.SECONDS))
            h.loadKey(VoiceKeySpec(0x25, 7, source.channelHz), ByteArray(32))
            release.countDown()
            waitFor { h.snapshot().discardedIqBlocks == 1L }
            assertTrue(h.drainCallEvents().events.isEmpty())
        } finally {
            release.countDown()
            h.close()
        }
    }

    @Test
    fun eventQueueOverrunIsBoundedAndExplicitWithActiveReconciliation() {
        val h =
            host({ s, first, ticket ->
                val events = (0..19).map { i -> event(s, first + i, ticket, id = first + i + 1) }
                VoiceBatch(emptyList(), emptyList(), events = events)
            })
        try {
            begin(h)
            for (i in 0..3) {
                offer(h, i * 16384L)
                waitFor { h.snapshot().inputNanos >= (i + 1) * 16_000_000L }
            }
            val b = h.drainCallEvents()
            assertEquals(64, b.events.size)
            assertEquals(95, b.lostEvents)
            assertEquals(1, b.active.size)
            assertEquals(159, b.events.last().sequence)
            assertEquals(b.lostEvents, h.snapshot().callEventDrops)
        } finally {
            h.close()
        }
    }

    @Test
    fun naturalEofFlushesTerminalEventsExactlyOnceWithoutMoreIq() {
        val finishes = AtomicLong()
        val h =
            VoiceHost({ s, _, ticket ->
                object : VoiceBackend {
                    override fun process(iq: ByteArray, bytes: Int, first: Long, ticket: Long) =
                        VoiceBatch(
                            emptyList(),
                            emptyList(),
                            events = listOf(event(s, first, ticket)),
                        )

                    override fun finish(ticket: Long) {
                        finishes.incrementAndGet()
                    }

                    override fun finishEvents(ticket: Long): List<VoiceCallEvent> {
                        finish(ticket)
                        return listOf(
                            event(s, 100, ticket, VoiceCallEventKind.END)
                                .copy(reason = VoiceCallEventReason.END_OF_INPUT)
                        )
                    }

                    override fun close() {}
                }
            })
        try {
            begin(h)
            offer(h, 0)
            h.endSource("rf", true)
            waitFor { h.snapshot().finished }
            val events = h.drainCallEvents().events
            assertEquals(
                listOf(VoiceCallEventKind.START, VoiceCallEventKind.END),
                events.map { it.kind },
            )
            assertEquals(VoiceCallEventReason.END_OF_INPUT, events.last().reason)
            assertEquals(16384, events.last().sample)
            assertTrue(events.last().boundaryExclusive)
            Thread.sleep(30)
            assertEquals(1, finishes.get())
            assertTrue(h.drainCallEvents().events.isEmpty())
        } finally {
            h.close()
        }
    }

    @Test
    fun sourceGapClosesOldIdentityAndStaleMalformedEventsAreIgnored() {
        val h =
            host({ s, first, ticket ->
                VoiceBatch(
                    emptyList(),
                    emptyList(),
                    events =
                        listOf(
                            event(s, first, ticket - 1),
                            event(s, first + 16384, ticket),
                            event(s, first, ticket),
                        ),
                )
            })
        try {
            begin(h)
            offer(h, 0)
            waitFor { h.snapshot().inputNanos > 0 }
            val start = h.drainCallEvents().events.single()
            offer(h, 32768)
            waitFor { h.snapshot().inputNanos >= 32_000_000 }
            val events = h.drainCallEvents().events
            assertEquals(VoiceCallEventReason.INPUT_GAP, events.first().reason)
            assertEquals(16384, events.first().sample)
            assertEquals(32768, events.last().sample)
            assertNotEquals(start.call.revision, events.last().call.revision)
        } finally {
            h.close()
        }
    }

    @Test
    fun backendFailureMessagesCannotLeakSuppliedKey() {
        val h = host({ _, _, _ -> error("private material must not be surfaced") })
        try {
            begin(h)
            offer(h, 0)
            waitFor { h.snapshot().failure != null }
            assertEquals("IllegalStateException", h.snapshot().failure)
        } finally {
            h.close()
        }
    }

    @Test
    fun suppliedKeyIsCopiedAndReplacementReconfiguresOneBackendAtATime() {
        val configured = java.util.concurrent.CopyOnWriteArrayList<ByteArray>()
        val live = java.util.concurrent.atomic.AtomicInteger()
        val maxLive = java.util.concurrent.atomic.AtomicInteger()
        val closed = java.util.concurrent.atomic.AtomicInteger()
        val h =
            VoiceHost({ _, _, _ ->
                maxLive.accumulateAndGet(live.incrementAndGet(), Math::max)
                object : VoiceBackend {
                    override fun configureAes(keyId: Int, key: ByteArray) {
                        assertEquals(7, keyId)
                        configured.add(key.copyOf())
                    }

                    override fun process(iq: ByteArray, bytes: Int, first: Long, ticket: Long) =
                        VoiceBatch(emptyList(), emptyList())

                    override fun finish(ticket: Long) {}

                    override fun close() {
                        live.decrementAndGet()
                        closed.incrementAndGet()
                    }
                }
            })
        try {
            begin(h)
            val input = ByteArray(32) { 1 }
            val spec = VoiceKeySpec(0x25, 7, source.channelHz)
            h.loadKey(spec, input)
            input.fill(9)
            offer(h, 0)
            waitFor { configured.size == 1 }
            assertContentEquals(ByteArray(32) { 1 }, configured[0])
            h.loadKey(spec, ByteArray(32) { 2 })
            offer(h, 16384)
            waitFor { configured.size == 2 }
            assertContentEquals(ByteArray(32) { 2 }, configured[1])
            assertEquals(1, maxLive.get())
            assertEquals(1, closed.get())
            h.clearKey()
            offer(h, 32768)
            waitFor { h.snapshot().inputNanos >= 32_000_000 }
            assertEquals(2, configured.size)
        } finally {
            h.close()
            configured.forEach { it.fill(0) }
        }
    }

    @Test
    fun aesKeyLengthsAreExplicitAndRejectedReplacementClearsOldSelection() {
        val h = host({ _, _, _ -> VoiceBatch(emptyList(), emptyList()) })
        try {
            val short = VoiceKeySpec(VoiceKeySpec.AES_128, 7, source.channelHz)
            val long = short.copy(algorithm = VoiceKeySpec.AES_256)
            assertEquals(VoiceKeyLoadState.LOADED, h.loadKey(short, ByteArray(16)).state)
            assertEquals(VoiceKeySpec.AES_128, h.keyStatus().spec?.algorithm)
            assertEquals(VoiceKeyLoadState.INVALID_ARGUMENT, h.loadKey(short, ByteArray(32)).state)
            assertNull(h.snapshot().aesKeyId)
            assertEquals(VoiceKeyLoadState.INVALID_ARGUMENT, h.loadKey(long, ByteArray(16)).state)
            assertEquals(VoiceKeyLoadState.LOADED, h.loadKey(long, ByteArray(32)).state)
            assertEquals(
                VoiceKeyLoadState.UNSUPPORTED_ALGORITHM,
                h.loadKey(short.copy(algorithm = 0x26), ByteArray(16)).state,
            )
            assertNull(h.snapshot().aesKeyId)
        } finally {
            h.close()
        }
    }

    @Test
    fun sameIdDifferentAlgorithmCannotDeliverSpeechAndSwitchRetiresPendingAudio() =
        checkAlgorithmSwitch(VoiceKeySpec.AES_128)

    @Test
    fun arc4AlgorithmMismatchAndSwitchRetirePendingAudio() = checkAlgorithmSwitch(VoiceKeySpec.ARC4)

    private fun checkAlgorithmSwitch(selectedAlgorithm: Int) {
        val outputAlgorithm = java.util.concurrent.atomic.AtomicInteger(VoiceKeySpec.AES_256)
        val configured = java.util.concurrent.CopyOnWriteArrayList<Int>()
        val h =
            VoiceHost({ s, _, _ ->
                object : VoiceBackend {
                    override fun configureKey(algorithm: Int, keyId: Int, key: ByteArray) {
                        assertEquals(VoiceKeySpec.keyBytes(algorithm), key.size)
                        configured.add(algorithm)
                    }

                    override fun process(
                        iq: ByteArray,
                        bytes: Int,
                        first: Long,
                        ticket: Long,
                    ): VoiceBatch {
                        val call =
                            VoiceCall(
                                1,
                                124,
                                91,
                                4,
                                VoicePrivacy.PROTECTED,
                                true,
                                1,
                                ticket,
                                decrypted = true,
                                keyId = 7,
                                algorithm = outputAlgorithm.get(),
                            )
                        return VoiceBatch(
                            listOf(VoiceFrame(s, first, 0, call, 0, ShortArray(160))),
                            listOf(call),
                        )
                    }

                    override fun finish(ticket: Long) {}

                    override fun close() {}
                }
            })
        try {
            begin(h)
            val spec = VoiceKeySpec(selectedAlgorithm, 7, source.channelHz)
            h.loadKey(spec, ByteArray(VoiceKeySpec.keyBytes(selectedAlgorithm)))
            offer(h, 0)
            waitFor { h.snapshot().inputNanos > 0 }
            assertFalse(h.hasAudio())
            assertTrue(h.snapshot().history.isEmpty())
            outputAlgorithm.set(selectedAlgorithm)
            offer(h, 16384)
            waitFor { h.hasAudio() }
            val pending = assertNotNull(h.pollAudio())
            assertEquals(selectedAlgorithm, pending.frame.call.algorithm)
            h.loadKey(spec.copy(algorithm = VoiceKeySpec.AES_256), ByteArray(32))
            assertFalse(h.deliver(pending) { fail("previous algorithm escaped") })
            outputAlgorithm.set(VoiceKeySpec.AES_256)
            offer(h, 32768)
            waitFor { h.hasAudio() }
            assertEquals(listOf(selectedAlgorithm, VoiceKeySpec.AES_256), configured.toList())
            assertEquals(VoiceKeySpec.AES_256, h.pollAudio()?.frame?.call?.algorithm)
        } finally {
            h.close()
        }
    }

    @Test
    fun arc4RequiresExactlyFiveBytesAndInvalidReplacementClearsTheKey() {
        val h = host({ _, _, _ -> VoiceBatch(emptyList(), emptyList()) })
        try {
            val spec = VoiceKeySpec(VoiceKeySpec.ARC4, 7, source.channelHz)
            assertEquals(5, VoiceKeySpec.keyBytes(spec.algorithm))
            for (size in listOf(0, 4, 6, 16, 32)) {
                assertEquals(VoiceKeyLoadState.LOADED, h.loadKey(spec, ByteArray(5)).state)
                assertEquals(
                    VoiceKeyLoadState.INVALID_ARGUMENT,
                    h.loadKey(spec, ByteArray(size)).state,
                )
                assertNull(h.snapshot().aesKeyId)
            }
            assertEquals("ARC4", VoiceKeySpec.label(spec.algorithm))
            h.loadKey(spec, ByteArray(5))
            h.clearKey()
            assertEquals(VoiceKeyLoadState.EMPTY, h.keyStatus().state)
        } finally {
            h.close()
        }
    }
}
