package dev.carpathian.sdr

import dev.carpathian.sdr.core.decoders.*
import dev.carpathian.sdr.core.decoders.adsb.*
import dev.carpathian.sdr.core.decoders.ais.*
import dev.carpathian.sdr.core.decoders.aprs.*
import dev.carpathian.sdr.core.decoders.ism.*
import dev.carpathian.sdr.core.decoders.rs41.*
import java.util.Locale
import org.json.JSONArray
import org.json.JSONObject

internal fun reportTitle(r: PacketReport): String =
    when (r) {
        is IsmPacketReport -> "${r.event.reading.model} · ID ${r.event.reading.displayId}"
        is Rs41PacketReport -> "${r.event.frame.serial} · RS41 frame ${r.event.frame.frameNumber}"
        is AprsPacketReport -> "${r.packet.frame.source.text} → ${r.packet.frame.destination.text}"
        is AisPacketReport ->
            "${r.event.message.mmsi.toString().padStart(9,'0')} · AIS ${r.event.channel.nmea} · type ${r.event.message.type}"
        is AdsbPacketReport -> "${r.event.decoded.icao} · DF${r.event.decoded.frame.df}"
        else -> r.protocol
    }

internal fun reportText(r: PacketReport): String =
    when (r) {
        is IsmPacketReport -> ismReadingText(r.event.reading)
        is Rs41PacketReport -> sondeFrameText(r.event.frame)
        is AprsPacketReport -> packetText(r.packet)
        is AisPacketReport -> aisText(r.event.report)
        is AdsbPacketReport -> r.event.decoded.report.toString()
        else -> "Unknown packet type"
    }

private fun aisText(report: AisReport): String =
    when (report) {
        is AisReport.Dynamic ->
            listOf(
                    report.position?.let {
                        "%.5f, %.5f".format(Locale.US, it.latitude, it.longitude)
                    } ?: "Position unavailable",
                    report.speedKnots?.let {
                        "${if(report.speedAtLeast) "≥" else ""}%.1f kn".format(Locale.US, it)
                    } ?: "Speed unknown",
                    report.courseDegrees?.let { "COG %.1f°".format(Locale.US, it) }
                        ?: "Course unknown",
                    report.headingDegrees?.let { "Heading $it°" } ?: "Heading unknown",
                )
                .joinToString(" · ")
        is AisReport.Static ->
            listOfNotNull(
                    report.name,
                    report.callsign,
                    report.destination?.let { "To $it" },
                    report.shipType?.let { "Ship type $it" },
                )
                .joinToString(" · ")
                .ifBlank { "Static identity · unavailable fields" }
        is AisReport.Extended -> aisText(report.dynamic) + " · " + aisText(report.identity)
        is AisReport.Unsupported -> "Raw validated AIS · ${report.reason}"
    }

internal fun reportWire(r: PacketReport): String =
    (when (r) {
            is AprsPacketReport -> r.packet.frame.copyWire()
            is AisPacketReport -> r.event.message.copyWire()
            is AdsbPacketReport -> r.event.decoded.frame.copyBytes()
            is Rs41PacketReport -> r.event.frame.copyReceivedBytes()
            is IsmPacketReport -> r.event.reading.bits.copyBytes()
            else -> byteArrayOf()
        })
        .joinToString("") { "%02x".format(it.toInt() and 255) }

internal fun reportInformation(r: PacketReport): String =
    when (r) {
        is IsmPacketReport ->
            "${ismIntegrity(r.event.reading.integrity)} · ${r.event.reading.repetitions} repeats · ${r.event.reading.bits.bitCount} bits\nShort sensor IDs may collide or change after battery replacement. No location is transmitted."
        is Rs41PacketReport ->
            "GPS payload time: ${r.event.frame.gpsTime ?: "unknown"}\nFEC corrected bytes: ${r.event.frame.correctedPositions.size}; header corrected bits: ${r.event.frame.headerCorrectedBits}\nTemperature / humidity / pressure: unsupported"
        is AprsPacketReport ->
            r.packet.frame.copyInformation().joinToString("") { b ->
                val n = b.toInt() and 255
                if (n in 32..126) n.toChar().toString() else "\\x%02x".format(n)
            }
        is AisPacketReport ->
            AisNmea.sentences(r.event.message, r.event.channel, 0).joinToString("\n")
        is AdsbPacketReport -> "*${r.event.decoded.frame.hex};"
        else -> ""
    }

internal fun reportMapFocus(
    r: PacketReport,
    targets: List<ReceivedTarget> = emptyList(),
): ReceivedMapFocus? =
    when (r) {
        is Rs41PacketReport ->
            r.event.frame.position?.let {
                ReceivedMapFocus(
                    "rs41:frame:${r.source.sourceId}:${r.source.segmentId}:${r.observedSample}",
                    r.event.frame.serial,
                    ReceivedPosition(it.latitude, it.longitude, r.source, r.observedSample),
                    kind = ReceivedKind.SONDE,
                )
            }
        is AprsPacketReport -> packetMapFocus(r.packet)
        is AisPacketReport -> {
            val dynamic =
                when (val a = r.event.report) {
                    is AisReport.Dynamic -> a
                    is AisReport.Extended -> a.dynamic
                    else -> null
                }
            dynamic?.position?.let {
                ReceivedMapFocus(
                    "message:${r.source.sourceId}:${r.source.segmentId}:${r.observedSample}:${r.event.channel}",
                    r.event.report.mmsi.toString().padStart(9, '0'),
                    ReceivedPosition(it.latitude, it.longitude, r.source, r.observedSample),
                    kind = aisEntityKind(dynamic.mmsi, dynamic.navigationStatus).receivedKind(),
                    bearing = dynamic.courseDegrees.takeUnless { dynamic.navigationStatus == 14 },
                )
            }
        }
        is AdsbPacketReport ->
            r.resolvedPosition?.let { fix ->
                val position =
                    ReceivedPosition(
                        fix.value.latitude,
                        fix.value.longitude,
                        fix.source,
                        fix.sample,
                    )
                val plane = targets.firstOrNull { it.aircraft?.icao == r.event.decoded.icao }
                ReceivedMapFocus(
                    "adsb:frame:${r.source.sourceId}:${r.source.segmentId}:${r.observedSample}",
                    r.event.decoded.icao,
                    position,
                    kind = ReceivedKind.AIRCRAFT,
                    bearing =
                        plane?.let {
                            if (it.position == position) aircraftMapBearing(it)
                            else trailBearing(it, position)
                        },
                )
            }
        else -> null
    }

internal fun reportJson(r: PacketReport): JSONObject =
    JSONObject()
        .put("protocol", r.protocol)
        .put("source", r.source.sourceId)
        .put("segment", r.source.segmentId)
        .put("sampleRate", r.source.sampleRate)
        .put("observedSample", r.observedSample)
        .put("sampleUnit", if (r !is AprsPacketReport) "complex IQ" else "PCM")
        .put("hardwareCenterHz", r.source.hardwareCenterHz ?: JSONObject.NULL)
        .put("utcMillis", r.source.utcMillis(r.observedSample) ?: JSONObject.NULL)
        .put("wireHex", reportWire(r))
        .put("summary", reportText(r))
        .apply {
            reportMapFocus(r)?.position?.let {
                put("latitude", it.latitude)
                put("longitude", it.longitude)
            }
            when (r) {
                is IsmPacketReport -> {
                    val e = r.event
                    val v = e.reading
                    put("model", v.model)
                    put("family", v.family.name)
                    put("deviceId", v.deviceId.toUInt().toLong())
                    put("channel", v.channel ?: JSONObject.NULL)
                    put("temperatureCelsius", v.temperatureCelsius ?: JSONObject.NULL)
                    put("windAverageMps", v.windAverageMps ?: JSONObject.NULL)
                    put("windGustMps", v.windGustMps ?: JSONObject.NULL)
                    put("windDirectionDegrees", v.windDirectionDegrees ?: JSONObject.NULL)
                    put("rainTotalMm", v.rainTotalMm ?: JSONObject.NULL)
                    put("rainRateMmPerHour", v.rainRateMmPerHour ?: JSONObject.NULL)
                    put("pressureHpa", v.pressureHpa ?: JSONObject.NULL)
                    put("soilMoisturePercent", v.soilMoisturePercent ?: JSONObject.NULL)
                    put("batteryVolts", v.batteryVolts ?: JSONObject.NULL)
                    put("modulation", if (v.channelCenterHz == null) "OOK" else "FSK")
                    put("channelCenterHz", v.channelCenterHz ?: e.source.hardwareCenterHz)
                    put("humidityPercent", v.humidityPercent ?: JSONObject.NULL)
                    put("batteryOk", v.batteryOk ?: JSONObject.NULL)
                    put("integrity", v.integrity.name)
                    put("repetitions", v.repetitions)
                    put("bitCount", v.bits.bitCount)
                    put("signalSampleTwice", e.signalSampleTwice)
                }
                is Rs41PacketReport -> {
                    val f = r.event.frame
                    put("serial", f.serial)
                    put("frameNumber", f.frameNumber)
                    put("signalSampleTwice", r.event.signalSampleTwice)
                    put("batteryVolts", f.batteryVolts ?: JSONObject.NULL)
                    put("gpsWeek", f.gpsTime?.week ?: JSONObject.NULL)
                    put("gpsTimeOfWeekMillis", f.gpsTime?.timeOfWeekMillis ?: JSONObject.NULL)
                    put(
                        "ellipsoidAltitudeMetres",
                        f.position?.ellipsoidAltitudeMetres ?: JSONObject.NULL,
                    )
                    put(
                        "horizontalMetresPerSecond",
                        f.position?.horizontalMetresPerSecond ?: JSONObject.NULL,
                    )
                    put(
                        "verticalMetresPerSecond",
                        f.position?.verticalMetresPerSecond ?: JSONObject.NULL,
                    )
                    put("trackDegrees", f.position?.trackDegrees ?: JSONObject.NULL)
                    put("satellites", f.position?.satellites ?: JSONObject.NULL)
                }
                is AdsbPacketReport -> {
                    put("icao", r.event.decoded.icao)
                    put("df", r.event.decoded.frame.df)
                    put("parity", r.event.decoded.parity)
                    put("preambleSample", r.event.preambleSample)
                    put("avr", "*${r.event.decoded.frame.hex};")
                    put("decoded", r.event.decoded.report.toString())
                }
                is AisPacketReport -> {
                    val e = r.event
                    put("mmsi", e.report.mmsi)
                    put("type", e.message.type)
                    put("channel", e.channel.nmea)
                    put("channelOffsetHz", e.channelOffsetHz)
                    put("signalSampleTwice", e.signalSampleTwice)
                    put("correctedUtcMillis", e.receptionUtcMillis ?: JSONObject.NULL)
                    put("nmea", JSONArray(AisNmea.sentences(e.message, e.channel, 0)))
                    val d =
                        when (val a = e.report) {
                            is AisReport.Dynamic -> a
                            is AisReport.Extended -> a.dynamic
                            else -> null
                        }
                    val identity =
                        when (val a = e.report) {
                            is AisReport.Static -> a
                            is AisReport.Extended -> a.identity
                            else -> null
                        }
                    put("speedKnots", d?.speedKnots ?: JSONObject.NULL)
                    put("speedAtLeast", d?.speedAtLeast ?: false)
                    put("courseDegrees", d?.courseDegrees ?: JSONObject.NULL)
                    put("headingDegrees", d?.headingDegrees ?: JSONObject.NULL)
                    put("navigationStatus", d?.navigationStatus ?: JSONObject.NULL)
                    put("rateOfTurnRaw", d?.rateOfTurnRaw ?: JSONObject.NULL)
                    put("name", identity?.name ?: JSONObject.NULL)
                    put("callsign", identity?.callsign ?: JSONObject.NULL)
                    put("destination", identity?.destination ?: JSONObject.NULL)
                    put("shipType", identity?.shipType ?: JSONObject.NULL)
                }
                is AprsPacketReport -> {
                    put("from", r.packet.frame.source.text)
                    put("to", r.packet.frame.destination.text)
                    put("path", r.packet.frame.digipeaters.joinToString(",") { it.text })
                    put("channelOffsetHz", r.source.channelOffsetHz ?: JSONObject.NULL)
                }
            }
        }

internal fun aircraftText(a: Aircraft): String = buildString {
    append("ICAO ${a.icao}")
    a.barometricAltitudeFeet?.value?.let { append(" · Baro $it ft") }
    a.gnssAltitudeMetres?.value?.let { append(" · GNSS $it m") }
    a.velocity?.value?.let { v ->
        v.groundSpeedKnots?.let { append(" · Ground %.1f kn".format(Locale.US, it)) }
        v.trackDegrees?.let { append(" · Track %.1f°".format(Locale.US, it)) }
        v.headingDegrees?.let { append(" · Heading %.1f°".format(Locale.US, it)) }
        v.airspeedKnots?.let { append(" · Airspeed $it kn") }
    }
    a.squawk?.value?.let { append(" · Squawk $it") }
    append(" · heard sample ${a.lastHeard.sample}; position ${a.position?.sample ?: "unknown"}")
}

private fun sondePositionText(p: Rs41Position): String =
    "%.5f, %.5f · GPS ellipsoid %.0f m · Horizontal %.1f m/s · Vertical %.1f m/s · %d satellites"
        .format(
            Locale.US,
            p.latitude,
            p.longitude,
            p.ellipsoidAltitudeMetres,
            p.horizontalMetresPerSecond,
            p.verticalMetresPerSecond,
            p.satellites,
        ) + (p.trackDegrees?.let { " · Track %.1f°".format(Locale.US, it) } ?: "")

internal fun sondeFrameText(f: Rs41Frame): String =
    (f.position?.let(::sondePositionText) ?: "No valid position in this frame") +
        (f.batteryVolts?.let { " · Battery %.1f V".format(Locale.US, it) } ?: "")

internal fun sondeText(s: Rs41Sonde): String =
    (s.position?.value?.let(::sondePositionText) ?: "No valid position") +
        (s.batteryVolts?.value?.let { " · Battery %.1f V".format(Locale.US, it) } ?: "") +
        " · Frame ${s.lastHeard.value} · Heard sample ${s.lastHeard.sample}; position ${s.position?.sample ?: "unknown"} · Calibration ${s.calibrationFragments}/51"

internal fun ismIntegrity(value: IsmIntegrity) =
    when (value) {
        IsmIntegrity.CRC8 -> "CRC8 checked"
        IsmIntegrity.CHECKSUM -> "Checksum checked"
        IsmIntegrity.REPEATED_NO_CHECKSUM -> "Repeat-checked · no checksum"
    }

internal fun ismReadingText(v: IsmReading): String =
    ismMeasurements(
        v.temperatureCelsius,
        v.humidityPercent,
        v.windAverageMps,
        v.windGustMps,
        v.windDirectionDegrees,
        v.rainTotalMm,
        v.rainRateMmPerHour,
        v.pressureHpa,
        v.soilMoisturePercent,
        v.batteryVolts,
    ) +
        (v.channel?.let { " · CH $it" } ?: "") +
        (v.batteryOk?.let { if (it) " · Battery OK" else " · Battery low" }
            ?: " · Battery unknown") +
        " · ${ismIntegrity(v.integrity)}" +
        ismFskChannel(v.channelCenterHz)

internal fun sensorText(s: IsmSensor): String =
    ismMeasurements(
        s.temperatureCelsius?.value,
        s.humidityPercent?.value,
        s.windAverageMps?.value,
        s.windGustMps?.value,
        s.windDirectionDegrees?.value,
        s.rainTotalMm?.value,
        s.rainRateMmPerHour?.value,
        s.pressureHpa?.value,
        s.soilMoisturePercent?.value,
        s.batteryVolts?.value,
    ) +
        (s.batteryOk?.let { if (it.value) " · Battery OK" else " · Battery low" }
            ?: " · Battery unknown") +
        " · ${ismIntegrity(s.integrity)}" +
        ismFskChannel(s.channelCenterHz)

private fun ismFskChannel(center: Long?) =
    center?.let { " · FSK %.3f MHz".format(Locale.US, it / 1e6) } ?: ""

private fun ismMeasurements(
    temp: Double?,
    humidity: Int?,
    wind: Double?,
    gust: Double?,
    direction: Double?,
    rain: Double?,
    rate: Double?,
    pressure: Double?,
    soilMoisture: Int?,
    batteryVolts: Double?,
): String =
    listOfNotNull(
            temp?.let { "%.1f °C".format(Locale.US, it) },
            humidity?.let { "$it %RH" },
            wind?.let { "Wind %.1f m/s".format(Locale.US, it) },
            gust?.let { "Gust %.1f m/s".format(Locale.US, it) },
            direction?.let { "%.1f°".format(Locale.US, it) },
            rain?.let { "Rain %.1f mm total".format(Locale.US, it) },
            rate?.let { "%.1f mm/h".format(Locale.US, it) },
            pressure?.let { "%.1f hPa".format(Locale.US, it) },
            soilMoisture?.let { "Soil $it%" },
            batteryVolts?.let { "%.1f V".format(Locale.US, it) },
        )
        .joinToString(" · ")
