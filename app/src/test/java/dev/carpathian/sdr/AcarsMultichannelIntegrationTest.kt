package dev.carpathian.sdr

import dev.carpathian.sdr.core.DemodMode
import dev.carpathian.sdr.core.decoders.acars.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class AcarsMultichannelIntegrationTest {
    @Test
    fun adaptersAreExclusiveAcrossReceiverWavAndLegacyReplay() {
        val coordinator = AcarsCoordinator()
        coordinator.setEnabled(true)
        coordinator.beginIqSource("receiver-1")
        assertTrue(coordinator.iq.host.snapshot().enabled)
        assertFalse(coordinator.host.snapshot().enabled)
        coordinator.beginPcmSource("wav-1")
        assertFalse(coordinator.iq.host.snapshot().enabled)
        assertTrue(coordinator.host.snapshot().enabled)
        coordinator.beginIqSource("receiver-2")
        coordinator.choosePreset("single")
        assertFalse(coordinator.iq.host.snapshot().enabled)
        assertTrue(coordinator.host.snapshot().enabled)
        assertEquals("receiver-2", coordinator.host.snapshot().source)
        coordinator.setEnabled(false)
    }

    @Test
    fun undoRestoresPlanIdentityAndItsActualCenter() {
        var enabled = false
        var plan = AviationPresets.EUROPE_ACARS.id
        val policy =
            DecoderSelection(
                mapOf("ACARS" to DecoderSwitch({ enabled }, { enabled = it })),
                { plan },
                { plan = it },
            )
        val tuning = DecoderTuning(131725000, 1024000, DemodMode.AM, 131625000)
        policy.setEnabled("ACARS", true, tuning)
        val saved = policy.snapshot()!!
        assertEquals(plan, saved.acarsPlanId)
        policy.receiverChanged(tuning.copy(centerHz = 131725000))
        assertFalse(enabled)
        plan = AviationPresets.NORTH_AMERICA_ACARS.id
        policy.restoreSession(saved, tuning)
        assertTrue(enabled)
        assertEquals(AviationPresets.EUROPE_ACARS.id, plan)
    }

    @Test
    fun upgradingSingleChannelPreferencesPreservesThatMode() {
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        val preferences = context.getSharedPreferences("radio", 0)
        preferences.edit().clear().putString("selectedDecoderV1", "ACARS").apply()
        val coordinator = AcarsCoordinator()
        coordinator.restore(context)
        assertEquals("single", coordinator.planId)
        assertTrue(coordinator.isPcm)
        preferences.edit().clear().apply()
    }

    @Test
    fun regionalPlanMustFitEveryCarrier() {
        val tuning = DecoderTuning(131725000, 1024000, DemodMode.AM, 131625000)
        assertTrue(decoderSupports("ACARS", tuning, AviationPresets.EUROPE_ACARS.id))
        assertFalse(decoderSupports("ACARS", tuning, AviationPresets.NORTH_AMERICA_ACARS.id))
    }
}
