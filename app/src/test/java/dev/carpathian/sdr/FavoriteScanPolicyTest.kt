package dev.carpathian.sdr

import dev.carpathian.sdr.core.*
import org.junit.Assert.*
import org.junit.Test

class FavoriteScanPolicyTest {
    private fun c(
        id: String,
        hz: Long = 146520000,
        decoder: String? = null,
        mode: DemodMode = DemodMode.NFM,
    ) = Channel(id, id, hz, mode, Channel.widths(mode).first(), favorite = true, decoder = decoder)

    @Test
    fun defaultOrderMatchesSuppliedFavoritesAndFrequencyOrderDoesNotMutateThem() {
        val list = listOf(c("b", 150000000), c("a", 140000000), c("c", 140000000))
        assertEquals(list, FavoriteScanPolicy.order(list, FavoriteScanOptions()))
        assertEquals(
            listOf("a", "c", "b"),
            FavoriteScanPolicy.order(list, FavoriteScanOptions(frequencyOrder = true)).map { it.id },
        )
        assertEquals("b", list.first().id)
    }

    @Test
    fun voicePolicyHandlesEveryDecoderAndBroadcastExplicitly() {
        for (decoder in listOf("ACARS", "AIS", "ADSB", "RS41", "ISM", "APRS", "SSTV", "RDS")) {
            assertNotNull(
                FavoriteScanPolicy.exclusion(c(decoder, decoder = decoder), FavoriteScanOptions())
            )
            assertNull(
                FavoriteScanPolicy.exclusion(
                    c(decoder, decoder = decoder),
                    FavoriteScanOptions(includeOther = true),
                )
            )
        }
        assertNull(FavoriteScanPolicy.exclusion(c("dmr", decoder = "DMR"), FavoriteScanOptions()))
        for (mode in listOf(DemodMode.AM, DemodMode.NFM, DemodMode.USB, DemodMode.LSB)) assertNull(
            FavoriteScanPolicy.exclusion(c("voice", mode = mode), FavoriteScanOptions())
        )
        assertNotNull(
            FavoriteScanPolicy.exclusion(c("fm", mode = DemodMode.WFM), FavoriteScanOptions())
        )
        assertNotNull(
            FavoriteScanPolicy.exclusion(
                c("not-favorite").copy(favorite = false),
                FavoriteScanOptions(includeOther = true),
            )
        )
    }

    @Test
    fun lockoutUsesIdentityAndDoesNotChangeSavedFavorites() {
        val channels = listOf(c("a"), c("b"), c("data", decoder = "AIS"))
        val scan = FavoriteScanCursor(channels, FavoriteScanOptions())
        assertEquals("a", scan.next()!!.id)
        assertEquals("b", scan.next()!!.id)
        assertEquals("a", scan.next()!!.id) // Skip revisits on the next sweep.
        scan.lockout("a")
        repeat(3) { assertEquals("b", scan.next()!!.id) }
        scan.lockout("b")
        assertNull(scan.next())
        assertTrue(channels.all { it.favorite })
        assertEquals("a", FavoriteScanCursor(channels, FavoriteScanOptions()).next()!!.id)
    }

    @Test
    fun invalidChannelsAreExcludedForThisSessionOnly() {
        val channels = listOf(c("a"), c("b"))
        val scan = FavoriteScanCursor(channels, FavoriteScanOptions())
        scan.exclude("a", "Unsupported receiver rate")
        assertEquals("b", scan.next()!!.id)
        assertEquals("Unsupported receiver rate", scan.excluded["a"])
        assertTrue(FavoriteScanCursor(channels, FavoriteScanOptions()).excluded.isEmpty())
    }

    @Test
    fun wholeBandwidthMarginRateAndGainGovernNcoReuse() {
        val s =
            RadioState(
                running = true,
                pooledIq = true,
                config = RadioConfig(146000000, 1024000, 14),
                receiver = ReceiverSettings(DemodMode.NFM),
            )
        val p = StationPreset("x", "x", s.config.copy(frequencyHz = 146387000), s.receiver)
        assertTrue(FavoriteScanPolicy.fitsSpan(s, p, null))
        assertFalse(
            FavoriteScanPolicy.fitsSpan(
                s,
                p.copy(radio = p.radio.copy(frequencyHz = 146387001)),
                null,
            )
        )
        assertFalse(
            FavoriteScanPolicy.fitsSpan(s, p.copy(radio = p.radio.copy(sampleRate = 2048000)), null)
        )
        assertFalse(
            FavoriteScanPolicy.fitsSpan(s, p.copy(radio = p.radio.copy(gainIndex = 15)), null)
        )
        assertTrue(
            FavoriteScanPolicy.fitsSpan(
                s,
                p.copy(radio = p.radio.copy(frequencyHz = 146012500)),
                "DMR",
            )
        )
        assertFalse(FavoriteScanPolicy.fitsSpan(s, p, "ADSB"))
    }

    @Test
    fun actualRSPFilterSpanWinsOverRawSampleRate() {
        val s =
            RadioState(
                running = true,
                rsp = true,
                pooledIq = true,
                iqFormat = SampleFormat.CS16_LE,
                config = RadioConfig(146000000, 2000000),
                receiver = ReceiverSettings(DemodMode.NFM),
                sourceCapabilities = RspSource.CAPABILITIES,
            )
        val p = StationPreset("x", "x", s.config.copy(frequencyHz = 146700000), s.receiver)
        assertFalse(FavoriteScanPolicy.fitsSpan(s, p, null))
        assertTrue(
            FavoriteScanPolicy.fitsSpan(
                s,
                p.copy(radio = p.radio.copy(frequencyHz = 146500000)),
                "DMR",
            )
        )
    }

    @Test
    fun shorterNcoObservationNeverShortensDecoderAcquisitionMinimum() {
        val o = FavoriteScanOptions()
        assertEquals(350L, o.observeMs(c("analog"), true))
        assertEquals(500L, o.observeMs(c("analog"), false))
        assertEquals(1200L, o.observeMs(c("dmr", decoder = "DMR"), true))
        assertEquals(2000L, o.observeMs(c("aprs", decoder = "APRS"), true))
        assertEquals(-71, o.threshold(c("a").copy(squelchDbfs = -71)))
        assertEquals(-75, o.threshold(c("a").copy(squelchDbfs = -120)))
    }

    @Test
    fun activityRequiresSustainedRfAndUsesClosingHysteresis() {
        val gate = ScanActivityGate(-75f)
        assertFalse(gate.observe(0, -70f))
        assertFalse(gate.observe(30, -90f)) // A spike does not stop scanning.
        assertFalse(gate.observe(100, -70f))
        assertTrue(gate.observe(180, -70f))
        assertTrue(gate.observe(250, -77f))
        assertEquals(0L, gate.quietFor(250))
        gate.observe(300, -90f)
        assertEquals(50L, gate.quietFor(300))
    }

    @Test
    fun validatedCallHoldsWithoutRequiringDecodedSpeech() {
        val gate = ScanActivityGate(-75f)
        assertTrue(gate.observe(100, -100f, decodedCall = true))
        gate.observe(200, -100f)
        assertEquals(100L, gate.quietFor(200))
    }

    @Test
    fun staleNanAndMissingObservationsCannotProveContinuousActivity() {
        val gate = ScanActivityGate(-75f)
        assertFalse(gate.observe(100, Float.NaN))
        gate.observe(200, -50f)
        assertTrue(gate.observe(300, -50f))
        gate.observe(250, -10f) // Out-of-order input does not renew the hold.
        assertEquals(100L, gate.quietFor(400))
        assertFalse(gate.observe(900, -50f)) // A gap requires fresh debounce.
    }
}
