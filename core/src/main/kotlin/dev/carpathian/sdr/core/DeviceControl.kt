package dev.carpathian.sdr.core

/** Controls exposed by a source for the selected hardware profile. */
sealed interface DeviceControl {
    val id: String
    val label: String

    data class IndexedGain(
        override val id: String,
        override val label: String,
        val options: GainCapabilities.Indexed,
    ) : DeviceControl

    data class Fixed(override val id: String, override val label: String, val value: String) :
        DeviceControl

    /**
     * Writable integer control for a specific hardware mode. Values are never readback.
     * [gainEffect] declares how a larger value changes effective RF gain, so generic tools can
     * step gain without naming a device; null means the control is not a gain control.
     */
    data class IntegerDeviceControl(
        override val id: String,
        override val label: String,
        val values: IntRange,
        val defaultValue: Int,
        val unit: String,
        val toggle: Boolean = false,
        val description: String? = null,
        val gainEffect: GainEffect? = null,
    ) : DeviceControl {
        init {
            require(defaultValue in values)
            require(!toggle || values == 0..1)
        }
    }
}

/** A frequency/rate combination and the control constraints that apply to it. */
data class QualifiedMode(
    val id: String,
    val frequencyRangeHz: LongRange,
    val sampleRate: Int,
    val fixedControls: List<DeviceControl.Fixed> = emptyList(),
    val integerControls: List<DeviceControl.IntegerDeviceControl> = emptyList(),
    val tunerFilterBandwidthHz: Int? = null,
    val rateWarning: String? = null,
) {
    init {
        require(id.isNotBlank() && frequencyRangeHz.first > 0 && !frequencyRangeHz.isEmpty())
        require(sampleRate > 0)
        require(tunerFilterBandwidthHz == null || tunerFilterBandwidthHz > 0)
    }

    fun adcResolution(): String? =
        fixedControls.firstOrNull { it.id == ADC_RESOLUTION_CONTROL }?.value

    fun rateLabel(): String =
        listOfNotNull(formatIqRate(sampleRate), adcResolution(), rateWarning).joinToString(" · ")

    val usableBandwidthHz: Int
        get() = minOf(sampleRate, tunerFilterBandwidthHz ?: sampleRate)

    fun accepts(config: RadioConfig): Boolean =
        config.frequencyHz in frequencyRangeHz && config.sampleRate == sampleRate
}

const val ADC_RESOLUTION_CONTROL = "source.adcResolution"

/** How increasing an integer control's value changes effective receive gain. */
enum class GainEffect {
    /** Larger value means more gain. */
    RAISES,

    /** Larger value means less gain (attenuation or gain reduction). */
    REDUCES,

    /** Toggle: 1 enables an automatic gain loop that can hide directional contrast. */
    AUTOMATIC,
}
