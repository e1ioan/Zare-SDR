package dev.carpathian.sdr

import android.content.Context
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class DecoderTransportStopTest {
    @Test
    fun stopDisablesEveryProtocolClearsPendingAndPersistsOff() {
        val context = RuntimeEnvironment.getApplication() as Context
        context.getSharedPreferences("radio", 0).edit().clear().commit()
        for (id in decoderOrder) {
            val enabled = decoderOrder.associateWith { false }.toMutableMap()
            val owner =
                DecoderSelection(
                    decoderOrder.associateWith { name ->
                        DecoderSwitch({ enabled.getValue(name) }, { enabled[name] = it })
                    }
                )
            owner.restore(context)
            owner.preparePlayback(id)
            owner.sourceStopped()
            owner.sourceStopped() // Stop is idempotent even before an input ever opens.
            assertNull(owner.active.value)
            assertNull(owner.snapshot())
            assertFalse(enabled.values.any { it })
            val next =
                DecoderSelection(
                    decoderOrder.associateWith { name ->
                        DecoderSwitch({ enabled.getValue(name) }, { enabled[name] = it })
                    }
                )
            next.restore(context)
            assertNull(next.active.value)
        }
    }

    @Test
    fun serviceStopClearsTheActualToggleButInternalRestartDoesNot() {
        val owner = RadioService.selection
        try {
            owner.setEnabled("RDS", true)
            RadioService.radio.stop("Internal profile restart")
            assertEquals("RDS", owner.active.value)
            assertTrue(RadioService.radio.rds.snapshot().enabled)
            RadioService.stop("Stopped from transport")
            assertNull(owner.active.value)
            assertFalse(RadioService.radio.rds.snapshot().enabled)
            owner.preparePlayback("SSTV")
            RadioService.stop("Stopped pending playback")
            assertNull(owner.snapshot())
            assertFalse(RadioService.decoders.state.value.enabled)
        } finally {
            RadioService.stop()
        }
    }
}
