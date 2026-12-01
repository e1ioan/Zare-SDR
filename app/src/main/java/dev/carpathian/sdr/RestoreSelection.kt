package dev.carpathian.sdr

import dev.carpathian.sdr.channels.ZoneSpectrumVisibility
import org.json.JSONArray

internal enum class RestorePart(val label: String) {
    SETTINGS("Settings"),
    SATELLITES("Satellites & reminders"),
    CHANNELS("Channels"),
    ZONES("Zones"),
    FAVORITES("Favorites"),
    BANDS("Bands & band memories"),
    CHANNEL_ORDER("Channel order & steps"),
}

/** Resolve the final state before writing a journal, so recovery never depends on UI choices. */
internal data class RestoreSelection(val parts: Set<RestorePart> = RestorePart.entries.toSet()) {
    fun apply(current: ConfigurationBackup, backup: ConfigurationBackup): ConfigurationBackup {
        require(parts.isNotEmpty()) { "Select something to restore" }
        val oldChannels = current.channels.associateBy { it.id }
        val savedChannels = backup.channels.associateBy { it.id }
        val channels =
            (if (RestorePart.CHANNELS in parts) backup.channels else current.channels).map { channel
                ->
                channel.copy(
                    favorite =
                        if (RestorePart.FAVORITES in parts)
                            savedChannels[channel.id]?.favorite ?: channel.favorite
                        else oldChannels[channel.id]?.favorite ?: false
                )
            }
        val ids = channels.map { it.id }.toSet()
        val zones = if (RestorePart.ZONES in parts) backup.zones else current.zones
        val zoneIds = zones.map { it.id }.toSet()
        val links =
            (if (RestorePart.ZONES in parts) backup.links else current.links).filter {
                it.channelId in ids && it.zoneId in zoneIds
            }
        val radio =
            (current.radio.keys + backup.radio.keys)
                .mapNotNull { key ->
                    val source =
                        if (
                            partFor(key) in parts &&
                                !(key == "lastDestinationV1" &&
                                    key !in backup.radio &&
                                    backup.preferences == null &&
                                    backup.satellites == null)
                        )
                            backup.radio
                        else current.radio
                    source[key]?.let { key to it }
                }
                .toMap()
                .toMutableMap()
        // Removing channels necessarily removes their references even when their category is kept.
        radio.keys
            .filter { it.startsWith("channelStepV1:") && it.removePrefix("channelStepV1:") !in ids }
            .forEach { radio.remove(it) }
        (radio["globalChannelOrderV1"] as? String)?.let { raw ->
            val a = JSONArray(raw)
            radio["globalChannelOrderV1"] =
                JSONArray(List(a.length()) { a.getString(it) }.filter { it in ids }.distinct())
                    .toString()
        }
        if (radio["lastChannelV1"] !in ids) radio.remove("lastChannelV1")
        if (radio["lastZoneV1"] !in zoneIds + "favorites") radio.remove("lastZoneV1")
        (radio[ZoneSpectrumVisibility.KEY] as? String)?.let { raw ->
            radio[ZoneSpectrumVisibility.KEY] =
                ZoneSpectrumVisibility.encode(ZoneSpectrumVisibility.decode(raw).intersect(zoneIds))
        }
        return ConfigurationBackup(
            channels,
            zones,
            links,
            radio,
            if (RestorePart.SETTINGS in parts) backup.builtIn else current.builtIn,
            if (RestorePart.SETTINGS in parts)
                backup.preferences?.let { current.preferences.orEmpty() + it }
                    ?: current.preferences
            else current.preferences,
            if (RestorePart.SATELLITES in parts) backup.satellites ?: current.satellites
            else current.satellites,
            if (RestorePart.SETTINGS in parts) backup.signalCatalog ?: current.signalCatalog
            else current.signalCatalog,
        )
    }

    private fun partFor(key: String) =
        when {
            key == "editableBandsV1" || key == BandRegionSelection.KEY || key == "bandMemoriesV1" -> RestorePart.BANDS
            key == "globalChannelOrderV1" || key.startsWith("channelStepV1:") ->
                RestorePart.CHANNEL_ORDER
            else -> RestorePart.SETTINGS
        }
}
