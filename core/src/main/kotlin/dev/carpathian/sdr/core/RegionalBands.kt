package dev.carpathian.sdr.core

import com.google.gson.JsonParser

data class BandRegion(val id: String, val name: String, val bands: List<String>)

/** Stable IDs are part of settings backups. Keep them when correcting a catalogue entry. */
object RegionalBands {
    const val ORIGINAL = "zare-original"
    val definitions: Map<String, BandShortcut>
    val regions: List<BandRegion>

    init {
        val data =
            checkNotNull(
                    RegionalBands::class.java.getResourceAsStream("/bands/regional-bands.json")
                )
                .bufferedReader()
                .use { JsonParser.parseReader(it).asJsonObject }
        definitions =
            data.getAsJsonObject("definitions").entrySet().associate { (id, value) ->
                val b = value.asJsonObject
                id to
                    BandShortcut(
                        FrequencyBand(b["lowHz"].asLong, b["highHz"].asLong, b["name"].asString),
                        b["entryHz"].asLong,
                        ReceiverSettings(DemodMode.valueOf(b["mode"].asString)),
                        b["stepHz"].asLong,
                        id,
                    )
            }
        KnownBands.validate(definitions.values.toList())
        regions =
            listOf(BandRegion(ORIGINAL, "Original Zare bands", KnownBands.defaults.map { it.id })) +
                data.getAsJsonObject("regions").entrySet().map { (id, value) ->
                    val group = value.asJsonObject
                    val ids = group["bands"].asJsonArray.map { it.asString }
                    check(ids.distinct() == ids && ids.all(definitions::containsKey))
                    BandRegion(id, group["name"].asString, ids)
                }
    }

    /** Preserve each band's identity, the user's local order and the catalogue's regional order. */
    fun visible(
        local: List<BandShortcut>,
        selected: Set<String>,
        hidden: Set<String>,
    ): List<BandShortcut> {
        val originals = KnownBands.defaults.mapTo(mutableSetOf()) { it.id }
        val overrides = local.associateBy { it.id }
        val personal =
            local.filter { it.id !in definitions && (it.id !in originals || ORIGINAL in selected) }
        val regional =
            regions
                .asSequence()
                .filter { it.id != ORIGINAL && it.id in selected }
                .flatMap { it.bands.asSequence() }
                .distinct()
                .filterNot(hidden::contains)
                .map { overrides[it] ?: definitions.getValue(it) }
        return personal + regional.toList()
    }
}
