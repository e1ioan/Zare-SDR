package dev.carpathian.sdr

import android.content.Context
import dev.carpathian.sdr.core.signalid.TargetWidths
import org.json.JSONObject

/** Portable preferences only; OS grants, keys and scheduling bookkeeping stay device-local. */
internal object BackupPreferences {
    private val keys =
        mapOf(
            "favorite-scan" to
                setOf("includeOther", "frequencyOrder", "observeMs", "resumeMs", "threshold"),
            "rspRfV1" to setOf("rsp.lna", "rsp.ifgr", "rsp.autoif"),
            "rsp1bRfV1" to setOf("rsp.lna", "rsp.ifgr", "rsp.autoif"),
            "receiver-start" to emptySet(),
            "signal-id" to setOf("manualWidth", "snap", "zoom"),
            "sstv-recording" to setOf("auto"),
            "spectrogram-recording" to setOf("auto"),
            "dmr-auto-iq" to setOf("mode"),
            "satellite-view" to setOf("compass"),
        )

    private fun supported(store: String, key: String) =
        if (store == "receiver-start") key.startsWith("rate:") && key.length in 6..256
        else key in keys.getValue(store)

    fun snapshot(context: Context): Map<String, Map<String, Any>> =
        keys.keys.associateWith { store ->
            context
                .getSharedPreferences(store, 0)
                .all
                .filter { (key, value) -> supported(store, key) && value != null }
                .mapValues { it.value!! }
        }

    fun decode(json: JSONObject): Map<String, Map<String, Any>> {
        require(json.length() <= keys.size)
        return json.keys().asSequence().associateWith { store ->
            require(store in keys) { "Unsupported settings store: $store" }
            val values = json.getJSONObject(store)
            require(values.length() <= 256)
            values.keys().asSequence().associateWith { key ->
                require(supported(store, key)) { "Unsupported setting: $store/$key" }
                val value = values.get(key)
                when {
                    key in setOf("includeOther", "frequencyOrder", "auto", "compass", "snap") -> {
                        require(value is Boolean)
                        value
                    }
                    key == "zoom" -> {
                        require(value is Number && value.toDouble() in 1.0..16.0)
                        value.toFloat()
                    }
                    else -> {
                        require(value is Number && value.toDouble() == value.toLong().toDouble())
                        val n = value.toLong()
                        val range =
                            when (key) {
                                "observeMs" -> 250L..3000L
                                "resumeMs" -> 0L..10000L
                                "threshold" -> -100L..-20L
                                "rsp.lna" -> 0L..9L
                                "rsp.ifgr" -> 20L..59L
                                "rsp.autoif" -> 0L..1L
                                "manualWidth" -> TargetWidths.MIN.toLong()..TargetWidths.MAX.toLong()
                                "mode" -> 0L..2L
                                else -> 1L..Int.MAX_VALUE.toLong()
                            }
                        val autoWidth = key == "manualWidth" && n == 0L
                        require(autoWidth || n in range) { "Invalid setting: $store/$key" }
                        if (key == "observeMs" || key == "resumeMs") n else n.toInt()
                    }
                }
            }
        }
    }

    @android.annotation.SuppressLint("ApplySharedPref", "UseKtx")
    fun restore(context: Context, stores: Map<String, Map<String, Any>>) {
        stores.forEach { (name, values) ->
            val prefs = context.getSharedPreferences(name, 0)
            val edit = prefs.edit()
            prefs.all.keys.filter { supported(name, it) }.forEach(edit::remove)
            values.forEach { (key, value) ->
                when (value) {
                    is Boolean -> edit.putBoolean(key, value)
                    is Int -> edit.putInt(key, value)
                    is Long -> edit.putLong(key, value)
                    is Float -> edit.putFloat(key, value)
                    else -> error("Unsupported preference")
                }
            }
            check(edit.commit()) { "Cannot restore $name settings; retry restore" }
        }
        RadioService.decoders.recording.reloadPreferences()
        RadioService.radio.textMonitor.wavs.reloadPreferences()
        RadioService.radio.dmr.autoRecorder?.reloadPreferences()
    }
}
