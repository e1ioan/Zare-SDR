package dev.carpathian.sdr

import dev.carpathian.sdr.core.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class ReceiverStartPreferencesTest {
    private fun prefs() =
        RuntimeEnvironment.getApplication().getSharedPreferences("receiver-start-test", 0).also {
            it.edit().clear().commit()
        }

    @Test
    fun explicitRateSurvivesLateDiscoveryOrReportsTheUnavailableClock() {
        val store = ReceiverStartPreferences(prefs())
        val caps = BuiltInRtlSource.CAPABILITIES
        val selected = RadioConfig(100_000_000, 2_400_000)
        store.remember(caps, selected.copy(sampleRate = 2_048_000))
        assertEquals(selected, store.resolve(caps, selected, exactRate = true))
        val failure = runCatching {
            store.resolve(caps, selected.copy(sampleRate = 8_192_000), true)
        }
        assertTrue(failure.exceptionOrNull()?.message.orEmpty().contains("unavailable"))
    }

    @Test
    fun lateHardwareDiscoveryOffersTheNearestQualifiedDecoderClockAtTheOriginalCenter() {
        val caps = BuiltInRtlSource.CAPABILITIES
        val rf = RadioConfig(1_090_000_000, 2_000_000)
        val tuning = DecoderTuning(rf.frequencyHz, rf.sampleRate, DemodMode.AM)
        val failure =
            assertThrows(UnavailableSourceRate::class.java) {
                ReceiverStartPreferences(prefs()).resolve(caps, rf, true)
            }
        assertEquals(2_048_000, failure.nearestFor(DecoderActivation("ADSB", tuning)))
        assertNull(failure.nearestFor(DecoderActivation("RDS", tuning)))
    }

    @Test
    fun swappingHardwareRetainsSeparateRateHistoryAcrossStoreRecreation() {
        val disk = prefs()
        val first = ReceiverStartPreferences(disk)
        first.remember(BuiltInRtlSource.CAPABILITIES, RadioConfig(146520000, 2048000, 14))
        val rsp = first.resolve(RspSource.CAPABILITIES, RadioConfig(146520000, 1800000, 14))
        first.remember(RspSource.CAPABILITIES, rsp)
        assertEquals(2000000, rsp.sampleRate)
        assertNull(rsp.gainIndex)
        val restored = ReceiverStartPreferences(disk)
        // Both boards support 2.048 MS/s. An ordinary Start follows the attached board.
        restored.remember(RspSource.CAPABILITIES, rsp.copy(sampleRate = 5_120_000))
        val shared = rsp.copy(sampleRate = 2_048_000)
        assertEquals(5_120_000, restored.resolve(RspSource.CAPABILITIES, shared).sampleRate)
        assertEquals(shared, restored.resolve(RspSource.CAPABILITIES, shared, exactRate = true))
        val rtl = restored.resolve(BuiltInRtlSource.CAPABILITIES, rsp)
        assertEquals(2048000, rtl.sampleRate)
        assertEquals(146520000L, rtl.frequencyHz)
    }

    @Test
    fun promotedRsp1bKeepsRateHistoryWithoutUsingItsDisplayNameAsKey() {
        val disk = prefs()
        disk.edit().putInt("rate:Experimental RSP1B", 2_000_000).commit()
        val b = RspSource.capabilitiesFor(isRsp1b = true, wideFieldTest = true)
        assertEquals("RSP1B", b.name)
        val store = ReceiverStartPreferences(disk)
        val config = store.resolve(b, RadioConfig(145_800_000, 1_800_000, 14))
        assertEquals(RadioConfig(145_800_000, 2_000_000), config)
        store.remember(b, config)
        assertEquals(2_000_000, disk.getInt("rate:Experimental RSP1B", 0))
        assertFalse(disk.contains("rate:RSP1B"))
        assertFalse(disk.contains("rate:${RspSource.CAPABILITIES.ratePreferenceId}"))
        val wide = RadioConfig(130_875_000, 5_120_000)
        store.remember(b, wide)
        assertEquals(5_120_000, disk.getInt("rate:Experimental RSP1B", 0))
        val restored = ReceiverStartPreferences(disk)
        assertEquals(wide, restored.resolve(b, wide.copy(sampleRate = 1_800_000)))
        val fromOtherReceiver = RadioConfig(1_090_000_000, 1_800_000)
        assertEquals(5_120_000, restored.resolve(b, fromOtherReceiver).sampleRate)
        val shipped = RspSource.capabilitiesFor(isRsp1b = true, wideFieldTest = false)
        val available = shipped.sampleRatesAt(fromOtherReceiver.frequencyHz)
        assertEquals(
            if (5_120_000 in available) 5_120_000 else 2_000_000,
            restored.resolve(shipped, fromOtherReceiver).sampleRate,
        )
        assertFalse(disk.contains("rate:${RspSource.CAPABILITIES.ratePreferenceId}"))
    }

    @Test
    fun supportedRsp1aKeepsOldRateHistorySeparateFromRsp1b() {
        val disk = prefs()
        disk
            .edit()
            .putInt("rate:Experimental RSP1A", 5_120_000)
            .putInt("rate:Experimental RSP1B", 2_000_000)
            .commit()
        val a = RspSource.CAPABILITIES
        val b = RspSource.RSP1B_CAPABILITIES
        assertEquals("RSP1A", a.name)
        assertEquals("RSP1B", b.name)
        val store = ReceiverStartPreferences(disk)
        val requested = RadioConfig(130_875_000, 1_800_000)
        assertEquals(5_120_000, store.resolve(a, requested).sampleRate)
        assertEquals(2_000_000, store.resolve(b, requested).sampleRate)
        store.remember(a, RadioConfig(130_875_000, 2_000_000))
        assertEquals(2_000_000, disk.getInt("rate:Experimental RSP1A", 0))
        assertEquals(2_000_000, disk.getInt("rate:Experimental RSP1B", 0))
        assertFalse(disk.contains("rate:RSP1A"))
        assertFalse(disk.contains("rate:RSP1B"))
    }

    @Test
    fun malformedOrUnqualifiedSavedRateCannotBecomeAHardwareRequest() {
        val disk = prefs()
        disk.edit().putString("rate:${RspSource.CAPABILITIES.ratePreferenceId}", "invalid").commit()
        val store = ReceiverStartPreferences(disk)
        assertEquals(2000000, store.resolve(RspSource.CAPABILITIES, RadioConfig()).sampleRate)
        store.remember(RspSource.CAPABILITIES, RadioConfig(100000000, 2400000))
        assertEquals(2000000, store.resolve(RspSource.CAPABILITIES, RadioConfig()).sampleRate)
    }

    @Test
    fun replayAndSyntheticSourcesDoNotOverwriteLiveRateHistory() {
        val disk = prefs()
        val store = ReceiverStartPreferences(disk)
        val caps = BuiltInRtlSource.CAPABILITIES
        store.remember(caps, RadioConfig(sampleRate = 2048000))
        store.remember(caps.copy(kind = SourceKind.REPLAY), RadioConfig(sampleRate = 1024000))
        store.remember(caps.copy(kind = SourceKind.SYNTHETIC), RadioConfig(sampleRate = 1024000))
        assertEquals(2048000, store.resolve(caps, RadioConfig(sampleRate = 2000000)).sampleRate)
    }
}
