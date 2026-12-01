package dev.carpathian.sdr

import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper
import androidx.core.content.edit
import dev.carpathian.sdr.core.*
import org.json.JSONObject

/** Bounded band preferences; no device/session handles and no automatic receiver start. */
class BandMemories(
    private val prefs: SharedPreferences,
    knownIds: Set<String> =
        KnownBands.shortcuts.map { it.id }.toSet() + RegionalBands.definitions.keys,
) {
    private val handler = Handler(Looper.getMainLooper())
    private val values = LinkedHashMap<String, SavedRadioSession>()
    private var dirty = false
    private val write = Runnable { flush() }

    init {
        val json =
            runCatching { JSONObject(prefs.getString("bandMemoriesV1", "{}")!!) }
                .getOrDefault(JSONObject())
        knownIds.forEach { id ->
            runCatching {
                val o = json.optJSONObject(id) ?: return@runCatching
                val p = StationPresets.decode(o.getString("preset")).single()
                val range = o.getDouble("range").toFloat()
                require(range.isFinite() && range in 20f..90f)
                values[id] =
                    SavedRadioSession(
                        p,
                        o.getBoolean("auto"),
                        range,
                        o.getBoolean("snap"),
                        o.optString("zone").takeIf { it.isNotBlank() },
                        o.optString("channel").takeIf { it.isNotBlank() },
                    )
            }
        }
    }

    fun read(shortcut: BandShortcut): SavedRadioSession? =
        values[shortcut.id]
            ?.takeIf { it.preset.radio.frequencyHz in shortcut.band.low..shortcut.band.high }
            ?.let { saved ->
                // The editable band defines modulation; an old tuning memory must not override it.
                saved.copy(
                    preset =
                        saved.preset.copy(
                            receiver = saved.preset.receiver.copy(mode = shortcut.receiver.mode)
                        )
                )
            }

    internal fun stored(id: String) = values[id]

    /** Commit a deletion (or Undo) and its tuning memory in the same settings write. */
    @android.annotation.SuppressLint("UseKtx")
    internal fun commitBandEdit(
        editor: SharedPreferences.Editor,
        id: String,
        memory: SavedRadioSession?,
    ) {
        val next = LinkedHashMap(values)
        if (memory == null) next.remove(id) else next[id] = memory
        check(editor.putString("bandMemoriesV1", encode(next)).commit()) { "Cannot save bands" }
        handler.removeCallbacks(write)
        values.clear()
        values.putAll(next)
        dirty = false
    }

    fun remember(
        value: SavedRadioSession,
        band: BandShortcut? =
            KnownBands.match(
                KnownBands.shortcuts,
                value.preset.radio.frequencyHz,
                value.preset.receiver.mode,
            ),
    ) {
        if (band == null || value.preset.radio.frequencyHz !in band.band.low..band.band.high) return
        val saved = value.copy(destination = "Radio")
        if (values[band.id] == saved) return
        values[band.id] = saved
        dirty = true
        handler.removeCallbacks(write)
        handler.postDelayed(write, 300)
    }

    fun flush() {
        handler.removeCallbacks(write)
        if (!dirty) return
        prefs.edit { putString("bandMemoriesV1", encode(values)) }
        dirty = false
    }

    private fun encode(entries: Map<String, SavedRadioSession>): String {
        val json = JSONObject()
        entries.forEach { (id, v) ->
            json.put(
                id.toString(),
                JSONObject()
                    .put("preset", StationPresets.encode(listOf(v.preset)))
                    .put("auto", v.autoLevel)
                    .put("range", v.range)
                    .put("snap", v.snap)
                    .put("zone", v.zone ?: "")
                    .put("channel", v.channel ?: ""),
            )
        }
        return json.toString()
    }
}
