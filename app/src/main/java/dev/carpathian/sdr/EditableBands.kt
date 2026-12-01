package dev.carpathian.sdr

import android.content.SharedPreferences
import androidx.compose.runtime.*
import dev.carpathian.sdr.core.*
import org.json.JSONArray
import org.json.JSONObject

internal object BandDisplayState {
    var bands by mutableStateOf(KnownBands.defaults)
}

class EditableBands(private val prefs: SharedPreferences) {
    private var local by mutableStateOf(KnownBands.defaults)
    internal var regions by mutableStateOf(BandRegionSelection())
        private set

    var entries by mutableStateOf<List<BandShortcut>>(emptyList())
        private set

    var error by mutableStateOf<String?>(null)
        private set

    init {
        try {
            val saved =
                prefs.getString("editableBandsV1", null)?.let(::decode) ?: KnownBands.defaults
            val selection =
                prefs.getString(BandRegionSelection.KEY, null)?.let(BandRegionSelection::decode)
                    ?: BandRegionSelection()
            validate(saved, selection)
            local = saved
            regions = selection
        } catch (e: Exception) {
            error = "Saved bands could not be loaded"
        }
        publish()
    }

    val memories = BandMemories(prefs, local.map { it.id }.toSet() + RegionalBands.definitions.keys)

    fun isPersonal(id: String) =
        id !in RegionalBands.definitions && KnownBands.defaults.none { it.id == id }

    private val missingOriginals: List<BandShortcut>
        get() = KnownBands.defaults.filter { original -> local.none { it.id == original.id } }

    internal fun isDeleted(id: String) =
        if (id in RegionalBands.definitions) id in regions.hidden else local.none { it.id == id }

    internal val deletedPresetCount: Int
        get() = missingOriginals.size + regions.hidden.size

    private fun withRestoredOriginals(): List<BandShortcut> {
        val result = local.toMutableList()
        val order = KnownBands.defaults.map { it.id }
        for (band in missingOriginals) {
            val following = order.drop(order.indexOf(band.id) + 1)
            val insertion = result.indexOfFirst { it.id in following }
            result.add(
                if (insertion >= 0) insertion else result.indexOfLast { it.id in order } + 1,
                band,
            )
        }
        return result
    }

    internal fun count(selection: BandRegionSelection, restoreDeleted: Boolean = false) =
        RegionalBands.visible(
                if (restoreDeleted) withRestoredOriginals() else local,
                selection.selected,
                if (restoreDeleted) emptySet() else selection.hidden,
            )
            .size

    internal fun applyRegions(selection: BandRegionSelection, restoreDeleted: Boolean = false) {
        if (restoreDeleted) persist(withRestoredOriginals(), selection.copy(hidden = emptySet()))
        else persist(local, selection)
    }

    fun save(value: BandShortcut) {
        val next =
            if (local.any { it.id == value.id }) local.map { if (it.id == value.id) value else it }
            else local + value
        persist(next, regions.copy(hidden = regions.hidden - value.id))
    }

    internal data class Deleted(
        val band: BandShortcut,
        val localIndex: Int,
        val memory: SavedRadioSession?,
    )

    internal fun delete(band: BandShortcut): Deleted {
        require(entries.any { it.id == band.id }) { "Band already removed" }
        val removed =
            Deleted(band, local.indexOfFirst { it.id == band.id }, memories.stored(band.id))
        val next =
            if (band.id in RegionalBands.definitions)
                regions.copy(hidden = regions.hidden + band.id)
            else regions
        persist(local.filterNot { it.id == band.id }, next, band.id, null)
        return removed
    }

    internal fun undo(deleted: Deleted) {
        val band = deleted.band
        val next = local.toMutableList()
        if (deleted.localIndex >= 0 && next.none { it.id == band.id })
            next.add(deleted.localIndex.coerceAtMost(next.size), band)
        persist(next, regions.copy(hidden = regions.hidden - band.id), band.id, deleted.memory)
    }

    @android.annotation.SuppressLint("UseKtx")
    private fun persist(
        next: List<BandShortcut>,
        selection: BandRegionSelection,
        memoryId: String? = null,
        memory: SavedRadioSession? = null,
    ) {
        validate(next, selection)
        val editor =
            prefs
                .edit()
                .putString("editableBandsV1", encode(next))
                .putString(BandRegionSelection.KEY, selection.encode())
        if (memoryId != null) memories.commitBandEdit(editor, memoryId, memory)
        else check(editor.commit()) { "Cannot save bands" }
        local = next
        regions = selection
        error = null
        publish()
    }

    private fun publish() {
        val visible = RegionalBands.visible(local, regions.selected, regions.hidden)
        KnownBands.configure(visible)
        entries = visible
        BandDisplayState.bands = visible
    }

    companion object {
        internal fun validate(local: List<BandShortcut>, selection: BandRegionSelection) {
            require(
                local.count { b ->
                    b.id !in RegionalBands.definitions && KnownBands.defaults.none { it.id == b.id }
                } <= KnownBands.MAX_LOCAL_BANDS
            ) {
                "Maximum ${KnownBands.MAX_LOCAL_BANDS} personal bands"
            }
            KnownBands.validate(local)
            KnownBands.validate(RegionalBands.visible(local, selection.selected, selection.hidden))
        }

        fun encode(values: List<BandShortcut>): String =
            JSONArray()
                .apply {
                    values.forEach { v ->
                        put(
                            JSONObject()
                                .put("id", v.id)
                                .put("name", v.band.label)
                                .put("low", v.band.low)
                                .put("high", v.band.high)
                                .put("entry", v.entryHz)
                                .put("mode", v.receiver.mode.name)
                                .put("step", v.stepHz)
                                .put("nfm", v.receiver.nfmBandwidthHz)
                                .put("am", v.receiver.amBandwidthHz)
                                .put("ssb", v.receiver.ssbBandwidthHz)
                        )
                    }
                }
                .toString()

        fun decode(raw: String): List<BandShortcut> {
            val a = JSONArray(raw)
            require(a.length() <= KnownBands.MAX_BANDS)
            return (0 until a.length()).map { i ->
                val o = a.getJSONObject(i)
                BandShortcut(
                    FrequencyBand(o.getLong("low"), o.getLong("high"), o.getString("name")),
                    o.getLong("entry"),
                    ReceiverSettings(
                        DemodMode.valueOf(o.getString("mode")),
                        nfmBandwidthHz = o.getInt("nfm"),
                        amBandwidthHz = o.getInt("am"),
                        ssbBandwidthHz = o.getInt("ssb"),
                    ),
                    o.getLong("step"),
                    o.getString("id"),
                )
            }
        }
    }
}
