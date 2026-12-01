package dev.carpathian.sdr.core.decoders

import dev.carpathian.sdr.core.decoders.adsb.*
import dev.carpathian.sdr.core.decoders.ais.*
import dev.carpathian.sdr.core.decoders.aprs.*
import dev.carpathian.sdr.core.decoders.ism.*
import dev.carpathian.sdr.core.decoders.rs41.*
import dev.carpathian.sdr.core.decoders.voice.*

data class ReceivedPosition(
    val latitude: Double,
    val longitude: Double,
    val source: ReceivedClock,
    val sample: Long,
) {
    init {
        require(
            latitude.isFinite() &&
                latitude in -90.0..90.0 &&
                longitude.isFinite() &&
                longitude in -180.0..180.0
        )
    }
}

enum class ReceivedKind {
    STATION,
    VESSEL,
    AUXILIARY_CRAFT,
    SAFETY_DEVICE,
    SAR_AIRCRAFT,
    AIRCRAFT,
    SONDE,
}

fun AisEntityKind.receivedKind(): ReceivedKind =
    when (this) {
        AisEntityKind.VESSEL -> ReceivedKind.VESSEL
        AisEntityKind.AUXILIARY_CRAFT -> ReceivedKind.AUXILIARY_CRAFT
        AisEntityKind.SAFETY_DEVICE -> ReceivedKind.SAFETY_DEVICE
        AisEntityKind.SAR_AIRCRAFT -> ReceivedKind.SAR_AIRCRAFT
    }

data class ReceivedTarget(
    val id: String,
    val protocol: String,
    val name: String,
    val lastReport: PacketReport,
    val position: ReceivedPosition?,
    val trail: List<ReceivedPosition>,
    val kind: ReceivedKind = ReceivedKind.STATION,
    val aircraft: Aircraft? = null,
    val sonde: Rs41Sonde? = null,
    val positionCourseDegrees: Double? = null,
)

/**
 * Independent bounded target state: up to 256 identities per protocol, 64 trail points per
 * identity. Raw packet-history turnover must not erase static identity or refresh stale positions.
 * Single owner; app repository serializes callers.
 */
class ReceivedTargetReducer {
    private val dstar = linkedMapOf<String, ReceivedTarget>()
    private val ysf = linkedMapOf<String, ReceivedTarget>()
    private val m17 = linkedMapOf<String, ReceivedTarget>()
    private val horus = linkedMapOf<String, ReceivedTarget>()
    private val dmr = DmrTargetTable()
    private val sensorTable = IsmSensorTable(256, 64)

    fun sensors() = sensorTable.snapshot()

    private val sondes = Rs41SondeTable(64, 64)
    private val sondeReports = mutableMapOf<String, Rs41PacketReport>()
    private val aprs = AprsStations()
    private val ais = AisVessels()
    private val planes = AdsbAircraftTable(256)
    private val planeReports = mutableMapOf<String, AdsbPacketReport>()

    fun aircraft(icao: String) = planes.snapshot().find { it.icao == icao }

    fun gap(protocol: String) {
        if (protocol == "dmr") dmr.gap()
        if (protocol == "adsb") planes.gap()
        if (protocol == "rs41") sondes.gap()
        if (protocol == "ism") sensorTable.gap()
    }

    private val trails = mutableMapOf<String, List<ReceivedPosition>>()

    fun accept(report: PacketReport) {
        if (report is DstarPositionReport) {
            val id = "dstar:${report.callsign}"
            val old = dstar[id]
            val previous = old?.lastReport as? DstarPositionReport
            if (
                previous?.source == report.source &&
                    (previous.observedSample >= report.observedSample || previous.fix == report.fix)
            )
                return
            val pos =
                ReceivedPosition(
                    report.fix.latitude,
                    report.fix.longitude,
                    report.source,
                    report.observedSample,
                )
            val trail =
                old?.trail.orEmpty().takeIf { it.lastOrNull()?.source == report.source }.orEmpty()
            val last = trail.lastOrNull()
            val distinct =
                if (last?.latitude == pos.latitude && last.longitude == pos.longitude)
                    trail.dropLast(1)
                else trail
            dstar.remove(id)
            dstar[id] =
                ReceivedTarget(
                    id,
                    "dstar",
                    report.callsign,
                    report,
                    pos,
                    (distinct + pos).takeLast(64),
                    positionCourseDegrees = report.fix.course,
                )
            while (dstar.size > 256) dstar.remove(dstar.keys.first())
            return
        }
        if (report is YsfPositionReport) {
            val id = "ysf:${report.callsign}"
            val old = ysf[id]
            val previous = old?.lastReport as? YsfPositionReport
            if (
                previous?.source == report.source &&
                    (previous.observedSample >= report.observedSample || previous.fix == report.fix)
            )
                return
            val pos =
                ReceivedPosition(
                    report.fix.latitude,
                    report.fix.longitude,
                    report.source,
                    report.observedSample,
                )
            val trail =
                old?.trail.orEmpty().takeIf { it.lastOrNull()?.source == report.source }.orEmpty()
            ysf.remove(id)
            ysf[id] =
                ReceivedTarget(id, "ysf", report.callsign, report, pos, (trail + pos).takeLast(64))
            while (ysf.size > 256) ysf.remove(ysf.keys.first())
            return
        }
        if (report is M17PositionReport) {
            val id = "m17:${report.callsign}"
            val old = m17[id]
            val prior = old?.lastReport as? M17PositionReport
            if (
                prior?.source == report.source &&
                    (prior.observedSample >= report.observedSample || prior.fix == report.fix)
            )
                return
            val fix = report.fix
            val pos =
                ReceivedPosition(fix.latitude, fix.longitude, report.source, report.observedSample)
            val previous =
                old?.trail.orEmpty().takeIf { it.lastOrNull()?.source == report.source }.orEmpty()
            m17.remove(id)
            m17[id] =
                ReceivedTarget(
                    id,
                    "m17",
                    report.callsign,
                    report,
                    pos,
                    (previous + pos).takeLast(64),
                    positionCourseDegrees = fix.courseDeg?.toDouble(),
                )
            while (m17.size > 256) m17.remove(m17.keys.first())
            return
        }
        if (report is HorusPacketReport) {
            val id = "horus:${report.source.sourceId}:${report.payloadId}"
            val old = horus[id]
            if (
                old?.lastReport?.source == report.source &&
                    old.lastReport.observedSample > report.observedSample
            )
                return
            val position =
                report.latitude?.let {
                    ReceivedPosition(it, report.longitude!!, report.source, report.observedSample)
                }
            val previous =
                old?.trail.orEmpty().takeIf { it.lastOrNull()?.source == report.source }.orEmpty()
            val trail = if (position == null) previous else (previous + position).takeLast(64)
            horus.remove(id)
            horus[id] =
                ReceivedTarget(
                    id,
                    "horus",
                    "Payload ${report.payloadId}",
                    report,
                    position ?: old?.position,
                    trail,
                    ReceivedKind.SONDE,
                )
            while (horus.size > 64) horus.remove(horus.keys.first())
            return
        }
        if (report is DmrPacketReport) {
            dmr.accept(report)
            return
        }
        if (report is IsmPacketReport) {
            sensorTable.accept(report.event)
            return
        }
        if (report is Rs41PacketReport) {
            sondes.accept(report.event)?.let { sondeReports[it.serial] = report }
            sondeReports.keys.retainAll(sondes.snapshot().map { it.serial }.toSet())
            return
        }
        if (report is AdsbPacketReport) {
            planes.accept(report.event)?.let { planeReports[it.icao] = report }
            planeReports.keys.retainAll(planes.snapshot().map { it.icao }.toSet())
            return
        }
        val id: String
        val position: ReceivedPosition?
        when (report) {
            is AprsPacketReport -> {
                val e = report.packet
                aprs.accept(e)
                id = "aprs:${e.source.sourceId}:${e.frame.source.text}"
                position =
                    (e.report as? AprsReport.Position)?.let {
                        ReceivedPosition(
                            it.latitude,
                            it.longitude,
                            report.source,
                            report.observedSample,
                        )
                    }
            }
            is AisPacketReport -> {
                val e = report.event
                ais.accept(e)
                id = "ais:${e.source.sourceId}:${e.report.mmsi}"
                val d =
                    when (val r = e.report) {
                        is AisReport.Dynamic -> r
                        is AisReport.Extended -> r.dynamic
                        else -> null
                    }
                position =
                    d?.position?.let {
                        ReceivedPosition(
                            it.latitude,
                            it.longitude,
                            report.source,
                            report.observedSample,
                        )
                    }
            }
            else -> return
        }
        position?.let { point ->
            val previous =
                trails[id]
                    .orEmpty()
                    .takeIf {
                        it.lastOrNull()?.source == point.source &&
                            kotlin.math.abs(
                                (it.lastOrNull()?.longitude ?: point.longitude) - point.longitude
                            ) <= 180
                    }
                    .orEmpty()
            if (previous.lastOrNull()?.sample?.let { it > point.sample } != true)
                trails[id] = (previous + point).takeLast(64)
        }
        val identities =
            aprs.snapshot().map { it.identity }.toSet() + ais.snapshot().map { it.identity }
        trails.keys.retainAll(identities)
    }

    fun clear(protocol: String) {
        if (protocol == "dstar") dstar.clear()
        if (protocol == "ysf") ysf.clear()
        if (protocol == "m17") m17.clear()
        if (protocol == "horus") horus.clear()
        if (protocol == "dmr") dmr.clear()
        if (protocol == "ism") sensorTable.clear()
        if (protocol == "rs41") {
            sondes.clear()
            sondeReports.clear()
        }
        if (protocol == "adsb") {
            planes.clear()
            planeReports.clear()
        }
        if (protocol == "aprs") aprs.clear() else if (protocol == "ais") ais.clear()
        trails.keys.removeAll { it.startsWith("$protocol:") }
    }

    fun snapshot(): List<ReceivedTarget> {
        val a =
            aprs.snapshot().map { s ->
                val p =
                    s.position?.let { position ->
                        s.lastPosition?.let {
                            ReceivedPosition(
                                position.latitude,
                                position.longitude,
                                it.source,
                                it.observedFlagEndSample,
                            )
                        }
                    }
                ReceivedTarget(
                    s.identity,
                    "aprs",
                    s.lastPacket.frame.source.text,
                    AprsPacketReport(s.lastPacket),
                    p,
                    trails[s.identity].orEmpty(),
                )
            }
        val b =
            ais.snapshot().map { v ->
                val p =
                    v.lastPosition?.let { value ->
                        value.value?.let { position ->
                            ReceivedPosition(
                                position.latitude,
                                position.longitude,
                                IqClock(
                                    value.source.sourceId,
                                    value.source.segmentId,
                                    value.source.sampleRate,
                                    value.source.hardwareCenterHz,
                                    value.source.sampleZeroUtcMillis,
                                ),
                                value.observedSample,
                            )
                        }
                    }
                ReceivedTarget(
                    v.identity,
                    "ais",
                    v.name?.value ?: v.callsign?.value ?: v.mmsi.toString().padStart(9, '0'),
                    AisPacketReport(v.lastReport),
                    p,
                    trails[v.identity].orEmpty(),
                    v.kind.receivedKind(),
                    positionCourseDegrees =
                        v.dynamic
                            ?.takeIf { dynamic ->
                                v.lastPosition?.let {
                                    dynamic.source == it.source &&
                                        dynamic.observedSample == it.observedSample
                                } == true
                            }
                            ?.value
                            ?.courseDegrees,
                )
            }
        val d =
            planes.snapshot().mapNotNull { plane ->
                planeReports[plane.icao]?.let { report ->
                    val pos =
                        plane.position?.let {
                            ReceivedPosition(
                                it.value.latitude,
                                it.value.longitude,
                                it.source,
                                it.sample,
                            )
                        }
                    val trail =
                        plane.trail.map {
                            ReceivedPosition(
                                it.value.latitude,
                                it.value.longitude,
                                it.source,
                                it.sample,
                            )
                        }
                    ReceivedTarget(
                        "adsb:icao:${plane.icao}",
                        "adsb",
                        plane.callsign?.value ?: plane.icao,
                        report,
                        pos,
                        trail,
                        ReceivedKind.AIRCRAFT,
                        plane,
                    )
                }
            }
        val e =
            sondes.snapshot().mapNotNull { s ->
                sondeReports[s.serial]?.let { report ->
                    val pos =
                        s.position?.let {
                            ReceivedPosition(
                                it.value.latitude,
                                it.value.longitude,
                                it.source,
                                it.sample,
                            )
                        }
                    val trail =
                        s.trail.map {
                            ReceivedPosition(
                                it.value.latitude,
                                it.value.longitude,
                                it.source,
                                it.sample,
                            )
                        }
                    ReceivedTarget(
                        "rs41:${s.serial}",
                        "rs41",
                        s.serial,
                        report,
                        pos,
                        trail,
                        ReceivedKind.SONDE,
                        sonde = s,
                    )
                }
            }
        return dstar.values.toList() +
            ysf.values.toList() +
            m17.values.toList() +
            horus.values.toList() +
            a +
            b +
            d +
            e +
            dmr.snapshot()
    }
}

fun receivedTargets(reports: List<PacketReport>): List<ReceivedTarget> =
    ReceivedTargetReducer().apply { reports.forEach(::accept) }.snapshot()
