package dev.carpathian.sdr

import dev.carpathian.sdr.core.*
import org.junit.Assert.*
import org.junit.Test

class DecoderTuningTest {
    private val names = listOf("RDS", "SSTV", "APRS", "AIS", "ADSB", "RS41", "ISM")

    private fun selection() = DecoderSelection(names.associateWith { DecoderSwitch({ false }, {}) })

    private val old =
        StationPreset(
            "x",
            "x",
            RadioConfig(100000000, 2048000, 17),
            ReceiverSettings.DEFAULT,
            zoom = 4f,
        )

    @Test
    fun wideAcarsGateChecksCapturedSpanDcAndUsableFilter() {
        val plan =
            dev.carpathian.sdr.core.decoders.acars.AviationPresets.NORTH_AMERICA_ACARS.acarsPlan()
        val native =
            DecoderTuning(
                plan.channelsHz.first(),
                5_120_000,
                DemodMode.AM,
                plan.centerHz,
                format = SampleFormat.CS16_LE,
                pooledIq = true,
                usableBandwidthHz = 5_000_000,
            )
        assertTrue(decoderSupports("ACARS", native, plan.id))
        for (bad in
            listOf(
                native.copy(usableBandwidthHz = 1_536_000),
                native.copy(centerHz = plan.channelsHz.first()),
                native.copy(centerHz = 128_000_000),
            )) assertFalse(decoderSupports("ACARS", bad, plan.id))
        val europe = dev.carpathian.sdr.core.decoders.acars.AviationPresets.EUROPE_ACARS.acarsPlan()
        val edgeCenter = europe.channelsHz.max() - 2_468_000
        val edge = native.copy(frequencyHz = europe.channelsHz.first(), centerHz = edgeCenter)
        assertTrue(decoderSupports("ACARS", edge, europe.id))
        assertFalse(decoderSupports("ACARS", edge.copy(centerHz = edgeCenter - 1), europe.id))
        assertTrue(plan.accepts(5_120_000, plan.centerHz))
        assertTrue(plan.acceptsPool(5_120_000, plan.centerHz))
        assertEquals(
            listOf(129_125_000L),
            dev.carpathian.sdr.core.decoders.acars.AviationPresets.NORTH_AMERICA_LOW.channelsHz,
        )
        assertEquals(
            listOf(136_850_000L),
            dev.carpathian.sdr.core.decoders.acars.AviationPresets.NORTH_AMERICA_HIGH.channelsHz,
        )
    }

    @Test
    fun profilesApplyTheirActualFrequencyRateAndModeBeforeActivation() {
        val expected =
            mapOf(
                "APRS" to 100000000L,
                "AIS" to 162000000L,
                "ADSB" to 1090000000L,
                "RS41" to 403275000L,
                "ISM" to 433920000L,
                "RDS" to 100000000L,
                "SSTV" to 100000000L,
            )
        for ((id, hz) in expected) {
            val profile = decoderProfile(old, id, if (id == "RS41") 403275000 else null)
            assertEquals(id, hz, profile.radio.frequencyHz)
            assertTrue(id, decoderSupports(id, profile.decoderTuning()))
            if (id == "RDS") assertEquals(DemodMode.WFM, profile.receiver.mode)
            if (id == "ADSB") assertEquals(2048000, profile.radio.sampleRate)
        }
    }

    @Test
    fun rdsSelectionSurvivesTheSameStationMovingToPooledRsp() {
        val selection = selection()
        val rsp =
            RadioState(
                    running = true,
                    rsp = true,
                    pooledIq = true,
                    iqFormat = SampleFormat.CS16_LE,
                    config = RadioConfig(100_000_000, 2_000_000),
                )
                .decoderTuning()
        selection.setEnabled("RDS", true, old.decoderTuning())
        selection.receiverChanged(rsp, sourceStarted = true)
        assertEquals(rsp, selection.snapshot()?.tuning)
        selection.receiverChanged(rsp)
        assertEquals("RDS", selection.active.value)
        selection.receiverChanged(rsp.copy(pooledIq = false), sourceStarted = true)
        assertEquals("RDS", selection.active.value)
        assertNull(selection.unavailableReason.value)
    }

    @Test
    fun preselectedAdsbBindsToTheActualCompatibleRspRateAtSourceStart() {
        val selection = selection()
        val adsb = decoderProfile(old, "ADSB").decoderTuning()
        val rsp = adsb.copy(sampleRate = 2_000_000, format = SampleFormat.CS16_LE, pooledIq = true)
        selection.setEnabled("ADSB", true, adsb)
        selection.receiverChanged(rsp, sourceStarted = true)
        assertEquals(rsp, selection.snapshot()?.tuning)
    }

    @Test
    fun eligibleClocksIgnoreWireEncodingAndDevice() {
        for (id in listOf("AIS", "RS41", "ISM")) {
            val tuning =
                decoderProfile(old, id, if (id == "RS41") 403_275_000 else null).decoderTuning()
            val native =
                tuning.copy(sampleRate = 2_000_000, format = SampleFormat.CS16_LE, pooledIq = true)
            assertTrue(id, decoderSupports(id, native))
            assertTrue(id, decoderSupports(id, native.copy(pooledIq = false)))
            assertTrue(id, decoderSupports(id, native.copy(sampleRate = 5_120_000)))
            assertFalse(id, decoderSupports(id, native.copy(centerHz = 145_000_000)))
            val selection = selection()
            selection.preparePlayback(id)
            selection.receiverChanged(native, sourceStarted = true)
            assertEquals(id, selection.active.value)
            assertEquals(native, selection.snapshot()?.tuning)
        }
    }

    @Test
    fun frequencyChangeTurnsOffEveryRfDecoderAndUndoRestoresItsCompleteState() {
        for (id in names) {
            val chosen = decoderProfile(old, id, if (id == "ISM") null else 403275000)
            val selection = selection()
            selection.setEnabled(id, true, chosen.decoderTuning())
            val undo = TuningUndo()
            undo.bind("receiver")
            val saved = SavedRadioSession(chosen.copy(zoom = 7f), decoder = selection.snapshot())
            undo.remember(saved, 5)
            selection.receiverChanged(
                chosen.decoderTuning().copy(frequencyHz = chosen.radio.frequencyHz + 12500)
            )
            assertNull(id, selection.active.value)
            undo.remember(
                saved.copy(decoder = null),
                5,
            ) // drag coalescing preserves the original decoder
            val restored = undo.peek()!!
            assertEquals(7f, restored.preset.zoom)
            selection.restoreSession(restored.decoder, restored.preset.decoderTuning())
            assertEquals(id, selection.active.value)
            assertEquals(chosen.decoderTuning(), selection.snapshot()!!.tuning)
            undo.commit(restored)
            assertFalse(undo.available)
        }
    }

    @Test
    fun ism868ProfileAndManualBandArePreserved() {
        val profile = decoderProfile(old, "ISM", 868300000)
        assertEquals(868300000L, profile.radio.frequencyHz)
        assertEquals(2048000, profile.radio.sampleRate)
        assertEquals(868950000L, decoderProfile(profile, "ISM", 868950000).radio.frequencyHz)
        assertTrue(decoderSupports("ISM", profile.decoderTuning()))
        assertEquals(profile.radio.frequencyHz, decoderProfile(profile, "ISM").radio.frequencyHz)
        assertEquals(433920000L, decoderProfile(profile, "ISM", 433920000).radio.frequencyHz)
        val native =
            profile
                .decoderTuning()
                .copy(sampleRate = 2000000, format = SampleFormat.CS16_LE, pooledIq = true)
        assertTrue(decoderSupports("ISM", native))
        assertFalse(decoderSupports("ISM", native.copy(centerHz = 868200000)))
        assertTrue(runCatching { decoderProfile(old, "ISM", 871000000) }.isFailure)
    }

    @Test
    fun fmBandWrongModeUnsupportedRateAndOffCenterIqCannotRemainEnabled() {
        val selection = selection()
        val rds = old.decoderTuning()
        selection.setEnabled("RDS", true, rds)
        selection.receiverChanged(rds.copy(mode = DemodMode.NFM))
        assertNotNull(selection.unavailableReason.value)
        assertFalse(decoderSupports("RDS", rds.copy(frequencyHz = 144800000)))
        assertTrue(
            runCatching { decoderProfile(old.copy(radio = RadioConfig(144800000)), "RDS") }
                .isFailure
        )
        val adsb = decoderProfile(old, "ADSB").decoderTuning()
        selection.setEnabled("ADSB", true, adsb)
        selection.receiverChanged(adsb.copy(sampleRate = 1024000))
        assertNotNull(selection.unavailableReason.value)
        val sonde = decoderProfile(old, "RS41", 403275000).decoderTuning()
        assertFalse(decoderSupports("RS41", sonde.copy(centerHz = 403000000)))
    }

    @Test
    fun preparingReplayDoesNotBindToOldRadioAndSourceMetadataIsNeverRelabelled() {
        val selection = selection()
        selection.preparePlayback("ISM")
        selection.receiverChanged(old.decoderTuning())
        assertEquals("ISM", selection.active.value)
        selection.receiverChanged(
            DecoderTuning(433920000, 1024000, DemodMode.NFM),
            sourceStarted = true,
        )
        assertEquals("ISM", selection.active.value)
        selection.preparePlayback("ADSB")
        selection.receiverChanged(
            DecoderTuning(1090000000, 1024000, DemodMode.NFM),
            sourceStarted = true,
        )
        assertEquals("ADSB", selection.active.value)
        assertEquals("Needs ≥ 2 MS/s", selection.unavailableReason.value)
        selection.preparePlayback("ISM")
        selection.cancelPendingSource()
        assertNull(selection.active.value)
        selection.preparePlayback("APRS")
        selection.pcmSourceStarted()
        assertTrue(selection.snapshot()!!.pcm)
        selection.preparePlayback("ISM")
        selection.pcmSourceStarted()
        assertNull(selection.active.value)
    }

    @Test
    fun restoringNoDecoderAndSameFrequencyGainOrDisplayChangesDoNotEnableOne() {
        val selection = selection()
        val p = decoderProfile(old, "ADSB")
        selection.setEnabled("ADSB", true, p.decoderTuning())
        selection.receiverChanged(
            p.copy(zoom = 12f, radio = p.radio.copy(gainIndex = 4)).decoderTuning()
        )
        assertEquals("ADSB", selection.active.value)
        selection.restoreSession(null, old.decoderTuning())
        assertNull(selection.active.value)
    }
}
