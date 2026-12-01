package dev.carpathian.sdr

import android.content.Context
import androidx.core.content.edit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

data class DecoderSwitch(val enabled: () -> Boolean, val setEnabled: (Boolean) -> Unit)

/**
 * UI/service activation policy. Workers, source clocks and retained results stay with their own
 * coordinators. Disable old input before enabling the new decoder.
 */
class DecoderSelection(
    private val switches: Map<String, DecoderSwitch>,
    private val acarsPlan: () -> String? = { null },
    private val restoreAcarsPlan: (String) -> Unit = {},
    private val voiceOptions: () -> dev.carpathian.sdr.core.decoders.voice.VoiceOptions? = { null },
    private val restoreVoiceOptions: (dev.carpathian.sdr.core.decoders.voice.VoiceOptions) -> Unit =
        {},
    private val userPlaybackAllowed: () -> Boolean = { true },
) {
    internal var onExplicitChange: (() -> Unit)? = null
    internal var trackedTuning: ((DecoderTuning) -> Boolean)? = null
    private val mutable = MutableStateFlow<String?>(null)
    val active = mutable.asStateFlow()
    private val unavailable = MutableStateFlow<String?>(null)
    val unavailableReason = unavailable.asStateFlow()
    private var preferences: android.content.SharedPreferences? = null
    private var restored = false
    private var session: DecoderActivation? = null

    private val diagnosticIds = MutableStateFlow<List<String>>(emptyList())
    internal val performanceDecoders = diagnosticIds.asStateFlow()
    private var diagnosticExtras = emptyList<String>()
    private var diagnosticTuning: DecoderTuning? = null

    @Synchronized
    internal fun beginPerformanceRun(tuning: DecoderTuning): List<String> {
        endPerformanceRun()
        val eligible =
            switches.keys.filter {
                decoderSupports(it, tuning, if (it == "ACARS") acarsPlan() else null)
            }
        diagnosticTuning = tuning
        diagnosticExtras = eligible.filter { !switches.getValue(it).enabled() }
        try {
            diagnosticExtras.forEach { switches.getValue(it).setEnabled(true) }
            diagnosticIds.value = eligible
        } catch (error: Exception) {
            endPerformanceRun()
            throw error
        }
        return eligible
    }

    @Synchronized
    internal fun endPerformanceRun() {
        diagnosticExtras.forEach { switches.getValue(it).setEnabled(false) }
        diagnosticExtras = emptyList()
        diagnosticIds.value = emptyList()
        diagnosticTuning = null
    }

    @Synchronized
    fun resetRestoration() {
        endPerformanceRun()
        switches.values.forEach { it.setEnabled(false) }
        mutable.value = null
        unavailable.value = null
        session = null
        restored = false
    }

    @Synchronized
    fun restore(context: Context, tuning: DecoderTuning? = null) {
        preferences = context.applicationContext.getSharedPreferences("radio", Context.MODE_PRIVATE)
        if (restored) return
        restored = true
        val prefs = preferences!!
        // Migrate the existing persistent RDS preference once.
        val saved =
            if (prefs.contains("selectedDecoderV1")) prefs.getString("selectedDecoderV1", null)
            else if (prefs.getBoolean("rdsEnabledV1", false)) "RDS" else null
        if (saved != null && saved in switches) {
            val restoredTuning =
                if (saved == "ACARS" && tuning != null) {
                    val center =
                        dev.carpathian.sdr.core.decoders.acars.AviationPresets.acars
                            .firstOrNull { it.id == acarsPlan() }
                            ?.centerHz ?: tuning.centerHz
                    tuning.copy(centerHz = center)
                } else tuning
            setEnabled(saved, true, restoredTuning)
        } else persist()
    }

    @Synchronized
    fun setEnabled(
        id: String,
        value: Boolean,
        tuning: DecoderTuning? = null,
        unavailableReason: String? = null,
    ) {
        endPerformanceRun()
        onExplicitChange?.invoke()
        val selected = requireNotNull(switches[id]) { "Unknown decoder: $id" }
        if (value) {
            val reason =
                unavailableReason
                    ?: tuning?.let {
                        decoderMatch(id, it, if (id == "ACARS") acarsPlan() else null).reason
                    }
            unavailable.value = reason
            switches.forEach { (other, control) ->
                if (other != id && control.enabled()) control.setEnabled(false)
            }
            selected.setEnabled(reason == null)
            mutable.value = id
            session =
                DecoderActivation(
                    id,
                    tuning,
                    acarsPlanId = if (id == "ACARS") acarsPlan() else null,
                )
        } else {
            selected.setEnabled(false)
            if (mutable.value == id) {
                unavailable.value = null
                mutable.value = null
                session = null
            }
        }
        persist()
    }

    @Synchronized
    fun snapshot(): DecoderActivation? =
        session?.let { if (it.id == "DMR") it.copy(voiceOptions = voiceOptions()) else it }

    @Synchronized
    fun preparePlayback(id: String) {
        check(userPlaybackAllowed()) { "Radio locked. Hold to unlock before playback." }
        setEnabled(id, true)
        session = checkNotNull(session).copy(pendingSource = true)
    }

    /** Explicit transport Stop cancels activation, including a decoder awaiting a source. */
    @Synchronized
    fun sourceStopped() {
        endPerformanceRun()
        switches.values.filter { it.enabled() }.forEach { it.setEnabled(false) }
        mutable.value = null
        unavailable.value = null
        session = null
        persist()
    }

    @Synchronized
    fun cancelPendingSource() {
        session?.takeIf { it.pendingSource }?.let { setEnabled(it.id, false) }
    }

    @Synchronized
    fun pcmSourceStarted() {
        val id = mutable.value ?: return
        if (dev.carpathian.sdr.core.DecoderEligibility.acceptsAudio(id))
            session = DecoderActivation(id, pcm = true)
        else setEnabled(id, false)
    }

    @Synchronized
    fun receiverChanged(tuning: DecoderTuning, sourceStarted: Boolean = false) {
        if (diagnosticTuning?.let { it != tuning } == true) endPerformanceRun()
        val current = session ?: return
        if (!sourceStarted && trackedTuning?.invoke(tuning) == true) {
            session = current.copy(tuning = tuning)
            return
        }
        if (current.pendingSource && !sourceStarted) return
        if (
            !sourceStarted &&
                !current.pendingSource &&
                unavailable.value == null &&
                current.tuning?.let { it.frequencyHz != tuning.frequencyHz } == true
        ) {
            setEnabled(current.id, false)
            return
        }
        val reason = decoderMatch(current.id, tuning, current.acarsPlanId).reason
        if (reason != null) {
            switches.getValue(current.id).setEnabled(false)
            unavailable.value = reason
        } else if (unavailable.value != null) {
            switches.getValue(current.id).setEnabled(true)
            unavailable.value = null
        } else if (
            (!sourceStarted && current.pcm) ||
                (current.tuning != null &&
                    !sameReceiver(current.tuning, tuning, current.id, sourceStarted))
        ) {
            setEnabled(current.id, false)
            return
        }
        session = current.copy(tuning = tuning, pendingSource = false)
    }

    @Synchronized
    fun restoreSession(saved: DecoderActivation?, tuning: DecoderTuning) {
        mutable.value?.let { setEnabled(it, false) }
        saved?.acarsPlanId?.let(restoreAcarsPlan)
        saved?.voiceOptions?.copy(ignorePrivacyMute = false)?.let(restoreVoiceOptions)
        if (saved != null) setEnabled(saved.id, true, tuning)
    }

    private fun sameReceiver(
        a: DecoderTuning,
        b: DecoderTuning,
        id: String,
        sourceStarted: Boolean,
    ) =
        a.frequencyHz == b.frequencyHz &&
            // RDS follows the station's fixed MPX clock across supported IQ sources.
            (id == "RDS" || a.sampleRate == b.sampleRate || sourceStarted) &&
            a.mode == b.mode &&
            (id !in
                listOf(
                    "ADSB",
                    "AIS",
                    "RS41",
                    "ISM",
                    "ACARS",
                    "DMR",
                    "M17",
                    "YSF",
                    "DSTAR",
                    "BALLOON",
                ) || a.centerHz == b.centerHz)

    private fun persist() {
        preferences?.edit {
            putString("selectedDecoderV1", mutable.value ?: "")
            putBoolean("rdsEnabledV1", mutable.value == "RDS")
        }
    }
}

internal val decoderOrder =
    listOf(
        "RDS",
        "ADSB",
        "ACARS",
        "AIS",
        "APRS",
        "SSTV",
        "RS41",
        "ISM",
        "DMR",
        "M17",
        "YSF",
        "DSTAR",
        "BALLOON",
    )

internal fun decoderLabel(id: String) =
    when (id) {
        "DMR" -> "DMR · Digital voice and data"
        "YSF" -> "YSF · Yaesu System Fusion"
        "DSTAR" -> "D-STAR · Digital voice"
        "M17" -> "M17 · Digital voice and data"
        "RDS" -> "RDS · FM station data"
        "ADSB" -> "ADS-B · Aircraft tracking"
        "ACARS" -> "ACARS · Aircraft messages"
        "AIS" -> "AIS · Ship tracking"
        "APRS" -> "APRS · Amateur packets"
        "SSTV" -> "SSTV · Radio images"
        "RS41" -> "RS41 · Weather sondes"
        "ISM" -> "ISM · Sensor data"
        "BALLOON" -> "Balloon · SSDV images / Horus"
        else -> id
    }
