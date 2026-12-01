package dev.carpathian.sdr

import com.google.gson.Gson
import dev.carpathian.sdr.core.satellite.*
import org.json.JSONArray
import org.json.JSONObject

/** Validate before any Room/preferences mutation; Gson bypasses model constructors on read. */
internal object SatelliteBackup {
    private val gson = Gson()

    fun encode(data: SatelliteData): String =
        gson.toJson(data.copy(status = "Saved satellite settings")).also { decode(it) }

    fun decode(raw: String): SatelliteData {
        require(raw.toByteArray(Charsets.UTF_8).size <= 2_000_000) {
            "Satellite settings exceed 2 MB"
        }
        BackupFormat.validateDepth(raw)
        val json = JSONObject(raw)
        require(
            json.has("entries") &&
                json.has("minimumElevation") &&
                json.has("predictionHours") &&
                json.has("autoUpdate")
        )
        require(json.get("autoUpdate") is Boolean)
        val data = requireNotNull(gson.fromJson(raw, SatelliteData::class.java))
        validateTypes(json, JSONObject(gson.toJson(data)))
        require(data.minimumElevation.isFinite() && data.minimumElevation in 0.0..89.0)
        require(data.predictionHours in 1..168 && data.receiveCatalogVersion in 0..1)
        data.observer?.copy()
        data.pointing?.copy()
        require(data.entries.size <= OrbitImport.MAX_SATELLITES)
        require(data.entries.map { it.catalogNumber }.distinct().size == data.entries.size)
        data.entries.forEach { entry ->
            entry.copy() // Reapply all constructor contracts.
            require(entry.name.length <= 1024 && entry.profiles.size <= 32)
            require(entry.profiles.map { it.id }.distinct().size == entry.profiles.size)
            entry.orbit?.let { orbit ->
                orbit.copy()
                require(orbit.catalogNumber == entry.catalogNumber)
            }
            entry.profiles.forEach {
                it.copy()
                require(it.id.length <= 256)
            }
        }
        val reminders = data.passReminders.orEmpty()
        require(reminders.size <= 4096)
        reminders.forEach { it.copy() }
        data.selectedCatalogNumber?.let { cat ->
            require(data.entries.any { it.catalogNumber == cat }) { "Unknown selected satellite" }
            data.selectedProfileId?.let { id ->
                require(data.entries.first { it.catalogNumber == cat }.profiles.any { it.id == id })
            }
        }
        require(data.selectedProfileId == null || data.selectedCatalogNumber != null)
        return data.copy(status = "Satellite settings restored")
    }

    private fun validateTypes(actual: Any, expected: Any) {
        when (expected) {
            is JSONObject -> {
                require(actual is JSONObject)
                actual.keys().forEach { key ->
                    // Gson omits null fields. Explicit nulls must also remain null on decoding.
                    if (actual.isNull(key)) require(!expected.has(key) || expected.isNull(key))
                    else {
                        require(expected.has(key)) { "Unsupported satellite field: $key" }
                        validateTypes(actual.get(key), expected.get(key))
                    }
                }
            }
            is JSONArray -> {
                require(actual is JSONArray && actual.length() == expected.length())
                for (i in 0 until actual.length()) validateTypes(actual.get(i), expected.get(i))
            }
            is Boolean -> require(actual is Boolean)
            is String -> require(actual is String)
            is Number -> {
                require(actual is Number && actual.toDouble().isFinite())
                if (expected is Int || expected is Long)
                    require(actual.toDouble() == actual.toLong().toDouble())
            }
            else -> require(actual == JSONObject.NULL)
        }
    }
}
