package dev.carpathian.sdr.core.foxhunt

import dev.carpathian.sdr.core.DeviceControl
import dev.carpathian.sdr.core.GainCapabilities
import dev.carpathian.sdr.core.GainEffect

sealed interface GainStep {
    /** Request this indexed tuner gain (indexed tables ascend with gain). */
    data class Indexed(val index: Int, val label: String) : GainStep

    /** Program this complete integer-control map. */
    data class Controls(val values: Map<String, Int>, val label: String) : GainStep

    data class Unavailable(val reason: String) : GainStep
}

/**
 * One explicit step toward lower effective gain, derived only from the source's declared
 * capability data. Automatic gain is switched to a fixed value first because AGC can erase
 * directional contrast.
 */
object FoxGainStep {
    /** Proposed step for dB-valued gain-reduction controls; not field-tested. */
    const val DB_STEP = 6

    fun down(
        indexed: GainCapabilities.Indexed?,
        currentIndex: Int?,
        integers: List<DeviceControl.IntegerDeviceControl>,
        programmed: Map<String, Int>,
    ): GainStep {
        if (integers.any { it.gainEffect != null }) return integerStep(integers, programmed)
        if (indexed == null) return GainStep.Unavailable("This source has no adjustable gain")
        if (currentIndex == null) {
            val count = indexed.count ?: return GainStep.Unavailable("Choose a fixed gain in RF gain")
            if (count <= 0) return GainStep.Unavailable("This source has no adjustable gain")
            val fixed = (count - 1) / 2
            return GainStep.Indexed(fixed, "Auto → fixed step $fixed of ${count - 1}")
        }
        if (currentIndex <= 0) return GainStep.Unavailable("Gain is already at its lowest step")
        return GainStep.Indexed(currentIndex - 1, "Step $currentIndex → ${currentIndex - 1}")
    }

    private fun integerStep(
        controls: List<DeviceControl.IntegerDeviceControl>,
        programmed: Map<String, Int>,
    ): GainStep {
        val values =
            controls.associate { it.id to (programmed[it.id] ?: it.defaultValue).coerceIn(it.values) }
        controls
            .firstOrNull { it.gainEffect == GainEffect.AUTOMATIC && values[it.id] == 1 }
            ?.let { auto ->
                return GainStep.Controls(values + (auto.id to 0), "${auto.label} off (fixed gain)")
            }
        val ordered =
            controls
                .filter { it.gainEffect == GainEffect.REDUCES || it.gainEffect == GainEffect.RAISES }
                .sortedBy { if (it.unit == "dB") 0 else 1 }
        for (control in ordered) {
            val current = values.getValue(control.id)
            val step = if (control.unit == "dB") DB_STEP else 1
            val next =
                if (control.gainEffect == GainEffect.REDUCES)
                    (current + step).coerceAtMost(control.values.last)
                else (current - step).coerceAtLeast(control.values.first)
            if (next != current)
                return GainStep.Controls(
                    values + (control.id to next),
                    "${control.label} $current → $next${if (control.unit.isBlank()) "" else " ${control.unit}"}",
                )
        }
        return GainStep.Unavailable("Gain is already at its lowest setting")
    }
}
