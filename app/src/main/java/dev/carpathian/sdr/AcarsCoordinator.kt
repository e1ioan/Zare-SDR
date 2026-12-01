package dev.carpathian.sdr

import android.content.Context
import androidx.core.content.edit
import dev.carpathian.sdr.core.decoders.*
import dev.carpathian.sdr.core.decoders.acars.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

/** One logical decoder, with independent IQ and original-rate WAV adapters. */
class AcarsCoordinator {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val mutablePreset = MutableStateFlow(AviationPresets.EUROPE_ACARS)
    val preset = mutablePreset.asStateFlow()
    private val pcmMode = MutableStateFlow(false)
    private val mutablePoolRoute = MutableStateFlow<AcarsPoolRoute?>(null)
    internal val poolRoute = mutablePoolRoute.asStateFlow()
    private val mutableLegacy = MutableStateFlow(false)
    val legacyMode = mutableLegacy.asStateFlow()
    val planId
        get() = if (mutableLegacy.value) "single" else preset.value.id

    private var enabled = false
    private var preferences: android.content.SharedPreferences? = null

    private fun makeDecoder(plan: AcarsChannelPlan) =
        AcarsIqDecoder(plan, AndroidIqRuntime, ::NativeAcarsFrontend)

    @Volatile private var delegate = makeDecoder(mutablePreset.value.acarsPlan())

    private val switchable =
        object : IqPacketDecoder {
            override val id = "acars-multichannel-iq"
            override val maxComplexSamples = 16384
            override val telemetry
                get() = delegate.telemetry

            override fun accepts(rate: Int, center: Long) = delegate.accepts(rate, center)

            override fun openWorker() = delegate.openWorker()
        }
    val pcm = PacketCoordinator(decoder = AcarsPacketDecoder(), protocol = "acars")
    val iq = IqPacketCoordinator(decoder = switchable, protocol = "acars")
    val host
        get() = pcm.host

    val state =
        combine(pcm.state, iq.state, pcmMode) { audio, radio, useAudio ->
                if (useAudio) audio else radio
            }
            .stateIn(scope, SharingStarted.Eagerly, iq.host.snapshot())
    val status = state.map { it.status }.stateIn(scope, SharingStarted.Eagerly, state.value.status)
    val inputIsPcm = pcmMode.asStateFlow()
    val isPcm
        get() = pcmMode.value

    @Synchronized fun isEnabled() = enabled

    @Synchronized
    fun setEnabled(value: Boolean) {
        enabled = value
        pcm.host.setEnabled(value && pcmMode.value)
        iq.host.setEnabled(value && !pcmMode.value)
        mutablePoolRoute.value?.signalControl()
    }

    @Synchronized
    fun restore(context: Context, configurationRestored: Boolean = false) {
        if (preferences != null && !configurationRestored) return
        preferences = context.applicationContext.getSharedPreferences("radio", Context.MODE_PRIVATE)
        val saved = preferences!!
        val defaultPlan =
            if (
                !saved.contains("acarsPlanV1") &&
                    saved.getString("selectedDecoderV1", null) == "ACARS"
            )
                "single"
            else AviationPresets.EUROPE_ACARS.id
        choosePreset(saved.getString("acarsPlanV1", defaultPlan)!!)
    }

    @Synchronized
    fun choosePreset(id: String) {
        val legacy = id == "single"
        val chosen =
            if (legacy) preset.value
            else AviationPresets.acars.firstOrNull { it.id == id } ?: AviationPresets.EUROPE_ACARS
        if (chosen.id != preset.value.id || legacy != mutableLegacy.value) {
            iq.host.setEnabled(false)
            pcm.host.setEnabled(false)
            mutableLegacy.value = legacy
            delegate = makeDecoder(chosen.acarsPlan())
            mutablePreset.value = chosen
            val rawSource = iq.host.snapshot().source
            if (!(pcmMode.value && pcm.host.snapshot().source?.startsWith("wav-") == true)) {
                pcmMode.value = legacy
                if (legacy && rawSource != null) pcm.host.beginSource(rawSource)
            }
            rawSource?.let { iq.host.beginSource(it) }
            setEnabled(enabled)
        }
        preferences?.edit { putString("acarsPlanV1", if (legacy) "single" else chosen.id) }
    }

    @Synchronized
    internal fun beginIqSource(id: String, route: AcarsPoolRoute? = null) {
        pcmMode.value = mutableLegacy.value
        if (mutableLegacy.value) pcm.host.beginSource(id) else pcm.host.setEnabled(false)
        iq.host.beginSource(id)
        mutablePoolRoute.value = route
        setEnabled(enabled)
    }

    @Synchronized
    fun beginPcmSource(id: String) {
        pcmMode.value = true
        mutablePoolRoute.value = null
        iq.host.setEnabled(false)
        pcm.host.beginSource(id)
        setEnabled(enabled)
    }

    // The pool publication gate already holds the IQ host lock. Read only
    // thread-safe state here, so preset changes never invert lock order.
    internal fun poolSelection(source: String, rate: Int, center: Long): AcarsPoolRoute.Selection? {
        val ticket = iq.host.ticket()
        val plan = delegate.plan
        if (pcmMode.value || !iq.host.wants(source, ticket) || !plan.acceptsPool(rate, center))
            return null
        return AcarsPoolRoute.Selection(plan, ticket)
    }

    fun clear() {
        if (isPcm) pcm.clear() else iq.clear()
    }
}
