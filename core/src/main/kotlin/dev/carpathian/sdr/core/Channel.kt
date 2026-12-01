package dev.carpathian.sdr.core

import java.text.Normalizer
import java.util.Locale

/** Channels have identity independently of the ordered zones that reference them. */
data class Channel(
    val id: String,
    val name: String,
    val freqHz: Long,
    val mode: DemodMode,
    val bandwidthHz: Int,
    val notes: String = "",
    val favorite: Boolean = false,
    val squelchDbfs: Int? = null,
    val gainIndex: Int? = null,
    val sampleRate: Int? = null,
    val agc: Boolean? = null,
    val legacySnapshot: String? = null,
    val zoom: Float? = null,
    val decoder: String? = null,
    val dmrKeyRef: String? = null,
) {
    init {
        require(dmrKeyRef == null || (dmrKeyRef.length <= 80 && dmrKeyRef.isNotBlank()))
        require(
            decoder == null ||
                decoder in
                    setOf(
                        "RDS",
                        "ADSB",
                        "ACARS",
                        "AIS",
                        "APRS",
                        "SSTV",
                        "RS41",
                        "ISM",
                        "DMR",
                        "YSF",
                        "DSTAR",
                        "M17",
                        "BALLOON",
                    )
        ) {
            "Unknown channel decoder"
        }
        require(id.isNotBlank() && id.length <= 80)
        require(name.isNotBlank() && name.length <= 80) { "Enter a name (up to 80 characters)" }
        require(freqHz in FrequencyInput.RADIO_RANGE_HZ) { "Frequency must be 0.001–2000 MHz" }
        require(bandwidthHz in 1..2_048_000)
        require(notes.length <= 2000)
        require(zoom == null || (zoom.isFinite() && zoom in 1f..16f)) { "Zoom must be 1–16×" }
        require(squelchDbfs == null || squelchDbfs == -120 || squelchDbfs in -100..-20) {
            "Squelch: blank, off, or −100 to −20 dBFS"
        }
        require(gainIndex == null || gainIndex in -1..255) { "Gain: blank, auto, or index 0–255" }
        require(sampleRate == null || sampleRate > 0)
    }

    /** Unsaved independent copy; memberships are copied by the editor, never recording links. */
    fun cloneAsNew(): Channel =
        copy(
            id = java.util.UUID.randomUUID().toString(),
            name =
                name.take(73).let {
                    if (it.lastOrNull()?.isHighSurrogate() == true) it.dropLast(1) else it
                } + " (copy)",
        )

    fun matches(query: String): Boolean {
        val text = fold("$name $notes")
        val mhz = String.format(Locale.US, "%.6f", freqHz / 1e6)
        return fold(query).trim().split(Regex("\\s+")).all { token ->
            token.isEmpty() ||
                text.contains(token) ||
                mhz.startsWith(token.replace(',', '.')) ||
                freqHz.toString().startsWith(token)
        }
    }

    fun resolve(current: StationPreset): StationPreset {
        val base = legacySnapshot?.let { StationPresets.decode(it).single() } ?: current
        require(bandwidthHz in widths(mode)) { "Unsupported $mode bandwidth: $bandwidthHz Hz" }
        var r = base.receiver.copy(mode = mode)
        r =
            when (mode) {
                DemodMode.NFM -> r.copy(nfmBandwidthHz = bandwidthHz)
                DemodMode.AM -> r.copy(amBandwidthHz = bandwidthHz)
                DemodMode.USB,
                DemodMode.LSB -> r.copy(ssbBandwidthHz = bandwidthHz)
                else -> r
            }
        // Empty advanced values always mean current, even for migrated presets after editing.
        r =
            r.copy(
                squelchEnabled = squelchDbfs?.let { it != -120 } ?: current.receiver.squelchEnabled,
                squelchDbfs = squelchDbfs?.takeIf { it != -120 } ?: current.receiver.squelchDbfs,
                amAgc = agc ?: current.receiver.amAgc,
            )
        return base.copy(
            id = id,
            name = name,
            zoom = zoom ?: base.zoom,
            radio =
                RadioConfig(
                    freqHz,
                    sampleRate ?: current.radio.sampleRate,
                    if (gainIndex == null) current.radio.gainIndex else gainIndex.takeIf { it >= 0 },
                ),
            receiver = r,
        )
    }

    companion object {
        fun widths(mode: DemodMode) =
            when (mode) {
                DemodMode.WFM -> listOf(200000)
                DemodMode.NFM -> listOf(12500, 25000)
                DemodMode.AM -> listOf(6000, 10000, 16000)
                else -> listOf(2400, 2800, 3200)
            }

        fun from(p: StationPreset) =
            Channel(
                p.id,
                p.name,
                p.radio.frequencyHz,
                p.receiver.mode,
                p.receiver.bandwidthHz,
                squelchDbfs = if (p.receiver.squelchEnabled) p.receiver.squelchDbfs else -120,
                gainIndex = p.radio.gainIndex ?: -1,
                sampleRate = p.radio.sampleRate,
                agc = p.receiver.amAgc,
                legacySnapshot = StationPresets.encode(listOf(p)),
                zoom = p.zoom,
            )
    }
}

fun fold(value: String) =
    Normalizer.normalize(value, Normalizer.Form.NFD)
        .replace(Regex("\\p{M}+"), "")
        .lowercase(Locale.ROOT)

fun zoneKey(value: String) =
    Normalizer.normalize(value.trim(), Normalizer.Form.NFC).lowercase(Locale.ROOT)

fun validZoneName(value: String): String {
    val name = value.trim()
    require(
        name.isNotBlank() && name.length <= 80 && name.none { it == ';' || it.isISOControl() }
    ) {
        "Zone name: 1–80 characters, without semicolons or line breaks"
    }
    require(zoneKey(name) !in listOf("all", "favorites", "★ favorites")) {
        "Choose a different zone name"
    }
    return name
}

data class ChannelZone(val id: String, val name: String, val sortOrder: Int)

data class ZoneLink(val zoneId: String, val channelId: String, val position: Int)

data class ChannelCatalog(
    val channels: List<Channel> = emptyList(),
    val zones: List<ChannelZone> = emptyList(),
    val links: List<ZoneLink> = emptyList(),
    val ready: Boolean = false,
) {
    fun visible(zone: String?, query: String = ""): List<Channel> {
        val filtered = channels.filter { it.matches(query) && (zone != "favorites" || it.favorite) }
        return if (zone == null || zone == "favorites")
            filtered.sortedWith(
                compareBy<Channel> { it.freqHz }.thenBy { fold(it.name) }.thenBy { it.id }
            )
        else {
            val order = links.filter { it.zoneId == zone }.associate { it.channelId to it.position }
            filtered
                .filter { it.id in order }
                .sortedWith(compareBy<Channel> { order[it.id] }.thenBy { it.id })
        }
    }

    fun tunedChannel(activeId: String?, hz: Long, mode: DemodMode): Channel? {
        val matches = channels.filter { it.freqHz == hz && it.mode == mode }
        return matches.find { it.id == activeId } ?: matches.singleOrNull()
    }

    fun zoneIds(channel: String) =
        links.filter { it.channelId == channel }.map { it.zoneId }.toSet()
}

/** A valid empty modern list is intentional; only unreadable/missing data falls back. */
object LegacyChannelMigration {
    data class Result(val stations: List<StationPreset>, val warning: String?)

    fun read(raw: String?, frequencies: Set<String>): Result {
        if (raw != null)
            runCatching { StationPresets.decode(raw) }
                .let { decoded -> if (decoded.isSuccess) return Result(decoded.getOrThrow(), null) }
        val recovered =
            frequencies
                .mapNotNull { it.toLongOrNull() }
                .filter { it in FrequencyInput.RADIO_RANGE_HZ }
                .sorted()
                .map {
                    StationPreset(
                        it.toString(),
                        String.format(Locale.US, "%.6f MHz", it / 1e6),
                        RadioConfig(it),
                        ReceiverSettings.DEFAULT,
                    )
                }
        return Result(
            recovered,
            if (raw != null)
                "Some saved-station data could not be read. The original has been kept; valid legacy frequencies were recovered."
            else null,
        )
    }
}
