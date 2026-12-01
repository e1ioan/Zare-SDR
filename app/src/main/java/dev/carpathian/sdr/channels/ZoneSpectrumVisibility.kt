package dev.carpathian.sdr.channels

import android.content.SharedPreferences
import androidx.compose.runtime.*
import androidx.core.content.edit
import dev.carpathian.sdr.core.Channel
import dev.carpathian.sdr.core.ChannelCatalog
import org.json.JSONArray

internal class ZoneSpectrumVisibility(private val prefs: SharedPreferences) {
    var hidden by
        mutableStateOf(
            runCatching { decode(prefs.getString(KEY, "[]") ?: "[]") }.getOrDefault(emptySet())
        )
        private set

    fun setVisible(zoneId: String, visible: Boolean) {
        hidden = if (visible) hidden - zoneId else hidden + zoneId
        prefs.edit { putString(KEY, encode(hidden)) }
    }

    companion object {
        const val KEY = "hiddenSpectrumZonesV1"

        fun decode(raw: String): Set<String> {
            val ids = JSONArray(raw)
            require(ids.length() <= 10000)
            return List(ids.length()) { index ->
                    ids.getString(index).also { require(it.length in 1..80) }
                }
                .toSet()
        }

        fun encode(ids: Set<String>): String = JSONArray(ids.sorted()).toString()

        fun channels(catalog: ChannelCatalog, hidden: Set<String>): List<Channel> {
            if (hidden.isEmpty()) return catalog.channels
            val memberships = catalog.links.groupBy { it.channelId }
            return catalog.channels.filter { channel ->
                val links = memberships[channel.id].orEmpty()
                links.isEmpty() || links.any { it.zoneId !in hidden }
            }
        }
    }
}
