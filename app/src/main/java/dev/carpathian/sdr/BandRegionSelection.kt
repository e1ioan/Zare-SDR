package dev.carpathian.sdr

import dev.carpathian.sdr.core.*
import org.json.JSONArray
import org.json.JSONObject

internal data class BandRegionSelection(
    val selected: Set<String> = setOf(RegionalBands.ORIGINAL),
    val hidden: Set<String> = emptySet(),
) {
    init {
        require(RegionalBands.regions.map { it.id }.containsAll(selected)) { "Unknown band region" }
        require(RegionalBands.definitions.keys.containsAll(hidden)) { "Unknown regional band" }
    }

    fun encode() =
        JSONObject()
            .put("selected", JSONArray(selected.toList()))
            .put("hidden", JSONArray(hidden.toList()))
            .toString()

    companion object {
        const val KEY = "bandRegionsV1"

        fun decode(raw: String): BandRegionSelection {
            val obj = JSONObject(raw)
            fun ids(key: String, max: Int): Set<String> {
                val a = obj.getJSONArray(key)
                require(a.length() <= max)
                return (0 until a.length())
                    .map { a.get(it) as String }
                    .toSet()
                    .also { require(it.size == a.length()) }
            }
            return BandRegionSelection(
                ids("selected", RegionalBands.regions.size),
                ids("hidden", RegionalBands.definitions.size),
            )
        }
    }
}
