package dev.carpathian.sdr.channels

import android.content.SharedPreferences
import androidx.compose.runtime.*
import androidx.core.content.edit
import dev.carpathian.sdr.core.*
import org.json.JSONArray

class ChannelOrderPreferences(private val prefs: SharedPreferences) {
    private var ids by
        mutableStateOf(
            runCatching {
                    val a = JSONArray(prefs.getString("globalChannelOrderV1", "[]"))
                    require(a.length() <= 10000)
                    List(a.length()) { a.getString(it).also { id -> require(id.length in 1..80) } }
                        .distinct()
                }
                .getOrDefault(emptyList())
        )

    fun visible(catalog: ChannelCatalog, zone: String?, query: String = ""): List<Channel> {
        val channels = catalog.visible(zone, query)
        return if (zone == null || zone == "favorites") ChannelOrdering.apply(channels, ids)
        else channels
    }

    fun reorder(catalog: ChannelCatalog, zone: String?, order: List<String>) {
        require(zone == null || zone == "favorites")
        ids =
            ChannelOrdering.reorder(
                catalog.visible(null),
                ids,
                catalog.visible(zone).map { it.id }.toSet(),
                order,
            )
        prefs.edit { putString("globalChannelOrderV1", JSONArray(ids).toString()) }
    }

    fun frequencyOrder() {
        ids = emptyList()
        prefs.edit { remove("globalChannelOrderV1") }
    }
}
