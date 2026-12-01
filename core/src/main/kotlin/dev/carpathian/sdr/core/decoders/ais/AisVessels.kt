package dev.carpathian.sdr.core.decoders.ais

enum class AisEntityKind {
    VESSEL,
    AUXILIARY_CRAFT,
    SAFETY_DEVICE,
    SAR_AIRCRAFT,
}

fun aisEntityKind(mmsi: Int, navigationStatus: Int? = null): AisEntityKind =
    when {
        navigationStatus == 14 -> AisEntityKind.SAFETY_DEVICE
        mmsi / 1_000_000 == 111 -> AisEntityKind.SAR_AIRCRAFT
        mmsi / 1_000_000 in listOf(970, 972, 974) -> AisEntityKind.SAFETY_DEVICE
        mmsi in 980_000_000..989_999_999 -> AisEntityKind.AUXILIARY_CRAFT
        else -> AisEntityKind.VESSEL
    }

data class AisValue<T>(val value: T?, val source: AisIqSource, val observedSample: Long)

/**
 * Bounded optional state reducer. Never uses arrival wall clock or refreshes a stale position
 * merely because static identity/another unknown position arrived.
 */
class AisVessels(private val capacity: Int = 256) {
    init {
        require(capacity in 1..4096)
    }

    data class Vessel(
        val identity: String,
        val mmsi: Int,
        val kind: AisEntityKind,
        val lastReport: AisEvent.Message,
        val dynamic: AisValue<AisReport.Dynamic>? = null,
        val lastPosition: AisValue<AisPosition>? = null,
        val name: AisValue<String>? = null,
        val callsign: AisValue<String>? = null,
        val imoOrFlagStateNumber: AisValue<Int>? = null,
        val shipType: AisValue<Int>? = null,
        val dimensions: AisValue<AisDimensions>? = null,
        val destination: AisValue<String>? = null,
        val draughtMeters: AisValue<Double>? = null,
        val eta: AisValue<AisEta>? = null,
        val mothershipMmsi: AisValue<Int>? = null,
    )

    private val vessels = LinkedHashMap<String, Vessel>()

    fun accept(event: AisEvent.Message) {
        if (event.report is AisReport.Unsupported) return
        val mmsi = event.report.mmsi
        val id = "ais:${event.source.sourceId}:$mmsi"
        val old = vessels[id]
        // A segment clock can only be compared within the SAME metadata/segment.
        if (
            old != null &&
                old.lastReport.source == event.source &&
                old.lastReport.observedSample > event.observedSample
        )
            return
        val kind = aisEntityKind(mmsi)
        var v = (old ?: Vessel(id, mmsi, kind, event)).copy(lastReport = event)
        fun <T> value(x: T?) = AisValue(x, event.source, event.observedSample)
        fun dynamic(d: AisReport.Dynamic) {
            v =
                v.copy(
                    dynamic = value(d),
                    lastPosition = d.position?.let { value(it) } ?: v.lastPosition,
                    kind = aisEntityKind(mmsi, d.navigationStatus),
                )
        }
        fun identity(s: AisReport.Static) {
            if (s.messageType == 5 || s.messageType == 19 || s.messageType == 24 && s.part == 0)
                v = v.copy(name = value(s.name))
            if (s.messageType == 5 || s.messageType == 24 && s.part == 1)
                v = v.copy(callsign = value(s.callsign))
            if (s.messageType == 5)
                v =
                    v.copy(
                        imoOrFlagStateNumber = value(s.imoOrFlagStateNumber),
                        destination = value(s.destination),
                        draughtMeters = value(s.draughtMeters),
                        eta = value(s.eta),
                    )
            if (s.messageType == 5 || s.messageType == 19 || s.messageType == 24 && s.part == 1)
                v =
                    v.copy(
                        shipType = value(s.shipType),
                        dimensions = value(s.dimensions),
                        mothershipMmsi = value(s.mothershipMmsi),
                    )
        }
        when (val r = event.report) {
            is AisReport.Dynamic -> dynamic(r)
            is AisReport.Static -> identity(r)
            is AisReport.Extended -> {
                dynamic(r.dynamic)
                identity(r.identity)
            }
            else -> Unit
        }
        vessels.remove(id)
        vessels[id] = v
        while (vessels.size > capacity) vessels.remove(vessels.keys.first())
    }

    fun snapshot(): List<Vessel> = vessels.values.toList()

    fun clear() = vessels.clear()
}
