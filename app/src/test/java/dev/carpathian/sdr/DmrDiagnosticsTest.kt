package dev.carpathian.sdr

import dev.carpathian.sdr.core.decoders.IqClock
import dev.carpathian.sdr.core.decoders.voice.*
import org.junit.Assert.*
import org.junit.Test

class DmrDiagnosticsTest {
    @Test
    fun keyAndCryptoStatusArePublicMetadataOnly() {
        val host = VoiceHost({ _, _, _ -> error("no worker needed") })
        try {
            val secret = ByteArray(32) { 0xAB.toByte() }
            host.loadKey(VoiceKeySpec(VoiceKeySpec.AES_256, 7, 438475000), secret)
            secret.fill(0)
            val state =
                host
                    .snapshot()
                    .copy(
                        crypto =
                            listOf(
                                VoiceCryptoStatus(1, 37, 16, 8, VoiceCryptoState.KEY_ID_MISMATCH)
                            ),
                        callEventDrops = 3,
                    )
            val text = dmrIqDiagnosticsText(state, null)
            assertTrue(text.contains("Key selection: LOADED"))
            assertTrue(text.contains("ID=7 channel=438475000 Hz"))
            assertTrue(text.contains("KEY_ID_MISMATCH"))
            assertTrue(text.contains("journal evictions=3 (metadata only"))
            assertTrue(text.contains("not exact PTT times"))
            assertFalse(text.contains("AB".repeat(32), ignoreCase = true))
            host.loadKey(VoiceKeySpec(99, 7, 438475000), ByteArray(32))
            assertTrue(
                dmrIqDiagnosticsText(host.snapshot(), null)
                    .contains("Key selection: UNSUPPORTED_ALGORITHM")
            )
            assertNull(host.snapshot().aesKeyId)
        } finally {
            host.close()
        }
    }

    @Test
    fun stoppedSnapshotClearlySeparatesRetiredEvidenceFromCurrentBackend() {
        val host = VoiceHost({ _, _, _ -> error("no worker needed") })
        try {
            val source =
                VoiceSource(IqClock("phone-7", "retired-segment", 2048000, 438475000), 438475000)
            val state =
                host
                    .snapshot()
                    .copy(
                        retiredSegment =
                            VoiceRetiredSegment(
                                7,
                                source,
                                500000,
                                "Source stopped",
                                VoiceDecoderStats(
                                    received = 30,
                                    emitted = 18,
                                    suppressed = 12,
                                    signalingFailures = 4,
                                ),
                            ),
                        observedDiagnostics =
                            VoiceDecoderStats(
                                received = 90,
                                emitted = 54,
                                suppressed = 36,
                                signalingFailures = 12,
                            ),
                        discardedIqBlocks = 8,
                        discardedIqComplex = 131072,
                    )
            val text = dmrIqDiagnosticsText(state, null)
            assertTrue(text.contains("Source unknown / waiting for IQ"))
            assertTrue(text.contains("Last retired decoder segment: revision 7 · Source stopped"))
            assertTrue(text.contains("Retired source phone-7 · segment retired-segment"))
            assertTrue(text.contains("Retired IQ 2048000 complex/s"))
            assertTrue(text.contains("500000 (exclusive)"))
            assertTrue(text.contains("Retired codec received=30 emitted=18 withheld=12"))
            assertTrue(text.contains("Codec observed lifetime received=90 emitted=54 withheld=36"))
            assertTrue(text.contains("Codec current backend received=0 emitted=0 withheld=0"))
            assertTrue(text.contains("Discarded accepted IQ: blocks=8 complex samples=131072"))
            assertTrue(text.contains("not in-flight stale results"))
        } finally {
            host.close()
        }
    }

    @Test
    fun mobileNeverClaimsAPhysicalSlot() {
        val mobile =
            VoiceCall(
                1,
                234002,
                92,
                4,
                VoicePrivacy.CLEAR,
                true,
                1,
                1,
                VoiceInputKind.MOBILE,
                false,
            )
        assertEquals("Handheld · slot unknown", dmrCallSlotLabel(mobile))
        assertEquals(
            "Direct · Slot 2",
            dmrCallSlotLabel(
                mobile.copy(slot = 2, inputKind = VoiceInputKind.DIRECT, slotKnown = true)
            ),
        )
        assertEquals(
            "Slot 1",
            dmrCallSlotLabel(mobile.copy(inputKind = VoiceInputKind.REPEATER, slotKnown = true)),
        )
    }

    @Test
    fun copiedSnapshotIncludesEachStageAndTruthfulSourceUnits() {
        val host = VoiceHost({ _, _, _ -> error("no worker needed") })
        try {
            val state =
                host
                    .snapshot()
                    .copy(
                        source =
                            VoiceSource(IqClock("phone", "segment", 1024000, 438000000), 438100000),
                        nextComplexSample = 123456,
                        diagnostics =
                            VoiceDecoderStats(
                                received = 324,
                                emitted = 54,
                                suppressed = 252,
                                signalingFailures = 52,
                            ),
                    )
            val text =
                dmrIqDiagnosticsText(
                    state,
                    RadioState(audioIqDropped = 1851392, audioUnderruns = 7),
                )
            assertTrue(text.contains("phone"))
            assertTrue(text.contains("segment"))
            assertTrue(text.contains("1024000 complex/s"))
            assertTrue(text.contains("438100000 Hz"))
            assertTrue(text.contains("Next original complex sample: 123456"))
            assertTrue(text.contains("received=324 emitted=54 withheld=252"))
            assertTrue(text.contains("signaling=52"))
            assertTrue(text.contains("starvation 7"))
            assertTrue(text.contains("missing complex samples=1851392"))
            assertTrue(text.contains("Compare deltas"))
        } finally {
            host.close()
        }
    }

    @Test
    fun absentSourceAndSpeakerStayUnknown() {
        val host = VoiceHost({ _, _, _ -> error("no worker needed") })
        try {
            val text = dmrIqDiagnosticsText(host.snapshot(), null)
            assertTrue(text.contains("Source unknown"))
            assertTrue(text.contains("Speaker diagnostics unavailable"))
            assertFalse(text.contains("NaN"))
        } finally {
            host.close()
        }
    }
}
