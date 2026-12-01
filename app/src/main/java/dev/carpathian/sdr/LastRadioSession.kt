package dev.carpathian.sdr

import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper
import androidx.core.content.edit
import dev.carpathian.sdr.core.*

/** UI/receiver preferences only: no source handles, playback positions or automatic start. */
data class SavedRadioSession(
    val preset: StationPreset,
    val autoLevel: Boolean = true,
    val range: Float = 45f,
    val snap: Boolean = true,
    val zone: String? = null,
    val channel: String? = null,
    val destination: String = "Radio",
    val decoder: DecoderActivation? = null,
)

class LastRadioSession(private val prefs: SharedPreferences) {
    private val handler = Handler(Looper.getMainLooper())
    private var pending: SavedRadioSession? = null
    private var written: SavedRadioSession? = null
    private val write = Runnable { flush() }

    fun read(): SavedRadioSession {
        val p =
            runCatching {
                    StationPresets.decode(
                            prefs.getString("lastReceiverV1", null) ?: error("legacy")
                        )
                        .single()
                }
                .getOrElse {
                    val receiver =
                        runCatching {
                                ReceiverSettings(
                                    DemodMode.valueOf(prefs.getString("demodMode", "WFM")!!),
                                    prefs.getInt("nfmBandwidth", 12500),
                                    prefs.getBoolean("squelchEnabled", false),
                                    prefs.getInt("squelchDbfs", -50),
                                    prefs.getInt("amBandwidth", 10000),
                                    prefs.getBoolean("amAgc", true),
                                    prefs.getInt("ssbBandwidth", 2800),
                                )
                            }
                            .getOrDefault(ReceiverSettings.DEFAULT)
                    val config =
                        runCatching {
                                RadioConfig(
                                    FrequencyInput.parseMhz(
                                        prefs.getString("frequency", "100.000000")!!,
                                        FrequencyInput.RADIO_RANGE_HZ,
                                    ),
                                    prefs.getInt("rate", 1024000),
                                    if (prefs.getBoolean("rfManualV1", true))
                                        prefs.getInt("rfGainIndexV1", 14)
                                    else null,
                                )
                            }
                            .getOrDefault(RadioConfig(gainIndex = 14))
                    StationPreset(
                        "last",
                        "Last session",
                        config,
                        receiver,
                        floor =
                            prefs.getFloat("floor", -100f).let {
                                if (it.isFinite()) it.coerceIn(-130f, -40f) else -100f
                            },
                        smoothing = prefs.getBoolean("spectrumSmoothing", true),
                    )
                }
        fun finite(key: String, default: Float, min: Float, max: Float) =
            prefs.getFloat(key, default).let {
                if (it.isFinite()) it.coerceIn(min, max) else default
            }
        return SavedRadioSession(
                p,
                prefs.getBoolean("autoDisplayLevel", true),
                finite("displayRange", 45f, 20f, 90f),
                prefs.getBoolean("snapGraphTaps", true),
                prefs.getString("lastZoneV1", null),
                prefs.getString("lastChannelV1", null),
                prefs.getString("lastDestinationV1", "Radio")?.takeIf {
                    it in listOf("Radio", "Channels", "Satellites", "Library")
                } ?: "Radio",
            )
            .also { written = it }
    }

    /** Coalesce rapid tuning/zoom gestures; no FFT/PCM logs or per-frame disk writes. */
    fun update(value: SavedRadioSession) {
        if (value == pending || (pending == null && value == written)) return
        pending = value
        handler.removeCallbacks(write)
        handler.postDelayed(write, 300)
    }

    fun flush() {
        handler.removeCallbacks(write)
        val v = pending ?: return
        pending = null
        if (v == written) return
        prefs.edit {
            putString("lastReceiverV1", StationPresets.encode(listOf(v.preset)))
            putBoolean("autoDisplayLevel", v.autoLevel)
            putFloat("displayRange", v.range)
            putBoolean("snapGraphTaps", v.snap)
            putString("lastZoneV1", v.zone)
            putString("lastChannelV1", v.channel)
            putString("lastDestinationV1", v.destination)
        }
        written = v
    }
}
