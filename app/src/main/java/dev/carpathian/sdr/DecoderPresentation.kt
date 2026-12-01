package dev.carpathian.sdr

import dev.carpathian.sdr.core.decoders.*
import dev.carpathian.sdr.core.decoders.acars.AcarsBlock
import dev.carpathian.sdr.core.decoders.acars.AcarsIqReport
import dev.carpathian.sdr.core.decoders.voice.*

internal fun decoderEntityLabel(protocol: String): String =
    when (protocol) {
        "AIS" -> "Vessels"
        "ADSB" -> "Aircraft"
        "RS41" -> "Sondes"
        "ISM" -> "Sensors"
        else -> "Stations"
    }

internal fun decoderMatches(query: String, vararg fields: String): Boolean =
    query.trim().split(Regex("\\s+")).all { word ->
        fields.any { it.contains(word, ignoreCase = true) }
    }

/** Decryption never reclassifies protected traffic as clear. Unknown stays explicit. */
internal fun dmrProtectionLabel(call: VoiceCall): String =
    when {
        call.privacy == VoicePrivacy.PROTECTED && call.bpKeyApplied -> "BP key applied"
        call.privacy == VoicePrivacy.PROTECTED && call.noAlgorithmHeader ->
            "Privacy (no algorithm header)"
        call.privacy == VoicePrivacy.PROTECTED && call.decrypted -> "Protected · decrypted"
        call.privacy == VoicePrivacy.PROTECTED -> "Protected"
        call.privacy == VoicePrivacy.CLEAR -> "Clear"
        else -> "Privacy unknown"
    }

internal fun dmrDestinationLabel(call: VoiceCall): String =
    when (call.group) {
        true -> "TG ${call.destination ?: "unknown"}"
        false -> "Private ${call.destination ?: "unknown"}"
        null -> "Destination ${call.destination ?: "unknown"}"
    }

/** Clock identity keeps replay segments and channel observations distinct. */
internal fun decoderReportKey(report: PacketReport): String =
    listOf(
            report.protocol,
            report.source.sourceId,
            report.source.segmentId,
            report.source.sampleRate,
            report.source.hardwareCenterHz,
            report.source.channelOffsetHz,
            report.observedSample,
            when (report) {
                is AcarsIqReport ->
                    "${report.channelHz}:" +
                        report.block.rawBytes.joinToString("") { "%02x".format(it.toInt() and 255) }
                is AcarsBlock ->
                    report.rawBytes.joinToString("") { "%02x".format(it.toInt() and 255) }
                is dev.carpathian.sdr.core.decoders.ism.IsmPacketReport ->
                    reportTitle(report) + ":" + report.event.reading.receptionKey
                else -> reportTitle(report) + ":" + reportWire(report)
            },
        )
        .joinToString("") { "${it.toString().length}:$it" }

/** Validate a draft before it can be persisted or sent to the existing command owner. */
internal fun acarsStartRequest(planId: String, mhz: String): String {
    if (planId != "single") {
        require(
            dev.carpathian.sdr.core.decoders.acars.AviationPresets.acars.any { it.id == planId }
        ) {
            "Unknown ACARS preset"
        }
        return planId
    }
    val hz = dev.carpathian.sdr.core.FrequencyInput.parseMhz(mhz)
    require(hz in 118000000L..137000000L) { "Enter 118–137 MHz" }
    return "single:$hz"
}
