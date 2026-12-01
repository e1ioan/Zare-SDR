package dev.carpathian.sdr

import dev.carpathian.sdr.core.decoders.*
import dev.carpathian.sdr.core.decoders.acars.AviationPresets
import dev.carpathian.sdr.core.decoders.ism.*
import dev.carpathian.sdr.core.decoders.voice.*
import org.junit.Assert.*
import org.junit.Test

class DecoderWorkspacePresentationTest {
    private fun call(privacy: VoicePrivacy, decrypted: Boolean = false, group: Boolean? = true) =
        VoiceCall(1, 2680123, 91, 1, privacy, group, decrypted = decrypted)

    @Test
    fun protectedWithoutDecryptionIsNeverCalledClear() {
        assertEquals("Protected", dmrProtectionLabel(call(VoicePrivacy.PROTECTED)))
        assertEquals(
            "Protected · decrypted",
            dmrProtectionLabel(call(VoicePrivacy.PROTECTED, true)),
        )
        val headerless = call(VoicePrivacy.PROTECTED).copy(noAlgorithmHeader = true)
        assertEquals("Privacy (no algorithm header)", dmrProtectionLabel(headerless))
        assertEquals(
            "BP key applied",
            dmrProtectionLabel(
                headerless.copy(
                    decrypted = true,
                    algorithm = dev.carpathian.sdr.core.decoders.voice.VoiceKeySpec.MOTOROLA_BP,
                )
            ),
        )
        assertEquals("Clear", dmrProtectionLabel(call(VoicePrivacy.CLEAR)))
        assertEquals("Privacy unknown", dmrProtectionLabel(call(VoicePrivacy.UNKNOWN)))
    }

    @Test
    fun missingCallTypeAndIdsAreExplicit() {
        assertEquals("TG 91", dmrDestinationLabel(call(VoicePrivacy.CLEAR)))
        assertEquals("Private 91", dmrDestinationLabel(call(VoicePrivacy.CLEAR, group = false)))
        assertEquals(
            "Destination unknown",
            dmrDestinationLabel(call(VoicePrivacy.UNKNOWN, group = null).copy(destination = null)),
        )
    }

    @Test
    fun searchMatchesAllWordsAcrossFieldsWithoutChangingInput() {
        val fields = arrayOf("Atlantic Star", "MMSI 263002810", "Porto")
        assertTrue(decoderMatches("  STAR   porto ", *fields))
        assertTrue(decoderMatches("263002", *fields))
        assertTrue(decoderMatches("", *fields))
        assertFalse(decoderMatches("star lisbon", *fields))
        assertEquals("Atlantic Star", fields[0])
    }

    @Test
    fun iqMapSelectionSurvivesRotationWithExactClockAndPosition() {
        val clock = IqClock("replay", "segment-old", 2000000, 162000000)
        val focus =
            ReceivedMapFocus(
                "vessel",
                "Atlantic Star",
                ReceivedPosition(41.1, -8.9, clock, 8589934593L),
                9,
            )
        val restored = restoreDecoderFocus(saveDecoderFocus(focus))
        assertEquals(focus, restored)
        assertNull(restored.position.source.sampleZeroUtcMillis)
        assertEquals(8589934593L, restored.position.sample)
        // A later station update must not mutate the saved report focus.
        val later = focus.copy(position = focus.position.copy(latitude = 42.0))
        assertEquals(41.1, restored.position.latitude, 0.0)
        assertNotEquals(later.position, restored.position)
    }

    @Test
    fun pcmMapSelectionRetainsOffsetAndKnownZeroUtc() {
        val clock = PacketClock("wav-file", "s1", 48000, 144800000, -2500, 0)
        val focus = ReceivedMapFocus("station", "N0CALL", ReceivedPosition(0.0, 0.0, clock, 1))
        assertEquals(focus, restoreDecoderFocus(saveDecoderFocus(focus)))
    }

    @Test
    fun unknownPcmRfIsNotRestoredAsZeroHz() {
        val focus =
            ReceivedMapFocus(
                "station",
                "N0CALL",
                ReceivedPosition(0.0, 0.0, PacketClock("wav-file", "s1", 48000), 1),
            )
        val restored = restoreDecoderFocus(saveDecoderFocus(focus))
        assertNull(restored.position.source.hardwareCenterHz)
        assertNull(restored.position.source.channelOffsetHz)
        assertNull(restored.position.source.sampleZeroUtcMillis)
    }

    private fun report(clock: ReceivedClock, sample: Long = 25) =
        object : PacketReport {
            override val protocol = "acars"
            override val source = clock
            override val observedSample = sample
        }

    @Test
    fun sameSampleOnAnotherSourceOrSegmentHasDifferentRowIdentity() {
        val first = PacketClock("live", "one", 64000, 131625000, 100000)
        val key = decoderReportKey(report(first))
        assertNotEquals(key, decoderReportKey(report(first.copy(sourceId = "replay"))))
        assertNotEquals(key, decoderReportKey(report(first.copy(segmentId = "two"))))
        assertNotEquals(key, decoderReportKey(report(first.copy(channelOffsetHz = -100000))))
        assertNotEquals(key, decoderReportKey(report(first, 26)))
        assertEquals(key, decoderReportKey(report(first)))
    }

    @Test
    fun acarsRowUsesChannelRatherThanCaptureCenter() {
        val r = report(PacketClock("live", "s", 64000, 131625000, 100000))
        assertEquals(131725000L, acarsChannel(r))
        assertNull(acarsChannel(report(PacketClock("wav", "s", 48000))))
    }

    @Test
    fun acarsDraftValidationDoesNotSilentlyAcceptUnknownPlansOrBadFrequency() {
        assertEquals("single:131725000", acarsStartRequest("single", "131.725"))
        assertEquals("single:118000000", acarsStartRequest("single", "118"))
        assertEquals("single:137000000", acarsStartRequest("single", "137"))
        for (value in listOf("117.999", "137.001", "", "not a frequency")) assertTrue(
            runCatching { acarsStartRequest("single", value) }.isFailure
        )
        assertTrue(runCatching { acarsStartRequest("missing", "131.725") }.isFailure)
        assertEquals(
            AviationPresets.EUROPE_ACARS.id,
            acarsStartRequest(AviationPresets.EUROPE_ACARS.id, "unused draft"),
        )
    }

    @Test
    fun distinctSensorReportsAtSameObservationDoNotShareRowKeys() {
        val reading =
            IsmReading(
                IsmFamily.NEXUS,
                "Nexus",
                1,
                null,
                20.0,
                null,
                true,
                null,
                IsmIntegrity.REPEATED_NO_CHECKSUM,
                3,
                IsmBits(byteArrayOf(1), 8),
            )
        val first =
            IsmPacketReport(
                IsmEvent.Reading(IqClock("live", "s", 1024000, 433920000), 25, 50, reading)
            )
        val second = first.copy(event = first.event.copy(reading = reading.copy(deviceId = 2)))
        assertNotEquals(decoderReportKey(first), decoderReportKey(second))
        assertEquals(decoderReportKey(first), decoderReportKey(first.copy()))
    }
}
