package dev.carpathian.sdr

import dev.carpathian.sdr.core.*
import org.junit.Assert.*
import org.junit.Test

class ChannelDecoderTest {
    private val base =
        StationPreset(
            "a",
            "A",
            RadioConfig(438475000, 1024000, 14),
            ReceiverSettings(DemodMode.NFM),
        )

    @Test
    fun nativeRateSavedChannelsUseExistingPoolContractsWithoutGuessingEncoding() {
        data class Case(val id: String, val hz: Long, val mode: DemodMode, val rate: Int)
        for ((id, hz, mode, rate) in
            listOf(
                Case("DMR", 438475000L, DemodMode.NFM, 2_000_000),
                Case("DMR", 438475000L, DemodMode.NFM, 5_120_000),
                Case("RDS", 92500000L, DemodMode.WFM, 2_000_000),
                Case("RS41", 402000000L, DemodMode.NFM, 2_000_000),
                Case("AIS", 162000000L, DemodMode.NFM, 2_000_000),
            )) {
            val settings =
                base.copy(radio = RadioConfig(hz, rate), receiver = ReceiverSettings(mode = mode))
            val channel = Channel.from(settings).copy(decoder = id)
            assertEquals(settings, channel.resolve(settings))
        }
    }

    @Test
    fun dmrKeepsFrequencyAndSavedSettings() {
        val c = Channel.from(base).copy(decoder = "DMR")
        assertEquals(base, c.resolve(base))
    }

    @Test
    fun noneKeepsOrdinaryReceiver() {
        val c = Channel.from(base)
        assertEquals(base, c.resolve(base))
    }

    @Test
    fun rdsOutsideBroadcastRetainsSavedRateAndGivesReason() {
        val p = Channel.from(base).copy(decoder = "RDS").resolve(base)
        assertEquals(base.radio.sampleRate, p.radio.sampleRate)
        assertNotNull(decoderMatch("RDS", p.decoderTuning()).reason)
    }

    @Test
    fun adsbInheritsExplicitReceiverRate() {
        val c = Channel("a", "Planes", 1090000000, DemodMode.NFM, 12500, decoder = "ADSB")
        val p = c.resolve(base)
        assertEquals(base.radio.sampleRate, p.radio.sampleRate)
        assertEquals(c.freqHz, p.radio.frequencyHz)
    }

    @Test
    fun savedAdsbRetainsExplicitRateAndInheritsAnEligibleRate() {
        val current = base.copy(radio = RadioConfig(1_090_000_000, 5_120_000))
        val state =
            RadioState(
                running = true,
                rsp = true,
                config = current.radio,
                pooledIq = true,
                iqFormat = SampleFormat.CS16_LE,
                sourceCapabilities = RspSource.capabilitiesFor(isRsp1b = true, wideFieldTest = true),
            )
        for (explicit in listOf(null, 5_120_000, 2_000_000)) {
            val channel =
                Channel(
                    "a",
                    "Planes",
                    current.radio.frequencyHz,
                    DemodMode.NFM,
                    12500,
                    sampleRate = explicit,
                    decoder = "ADSB",
                )
            val saved = channel.resolve(current)
            assertEquals(
                explicit ?: 5_120_000,
                state.receiverPreset(saved, protocol = "ADSB").radio.sampleRate,
            )
        }
    }

    @Test
    fun explicitIncompatibleRateIsPreserved() {
        val c =
            Channel(
                "a",
                "Planes",
                1090000000,
                DemodMode.NFM,
                12500,
                sampleRate = 1024000,
                decoder = "ADSB",
            )
        val p = c.resolve(base)
        assertEquals(1024000, p.radio.sampleRate)
        assertEquals("Needs ≥ 2 MS/s", decoderMatch("ADSB", p.decoderTuning()).reason)
    }

    @Test(expected = IllegalArgumentException::class)
    fun invalidDecoderRejected() {
        Channel.from(base).copy(decoder = "made-up")
    }
}
