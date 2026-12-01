package dev.carpathian.sdr.core.decoders.voice

/** Original complex-IQ observation coordinate; never playback time or an inferred PTT boundary. */
data class VoiceDataPosition(val sample: Long, val third: Int = 0) : Comparable<VoiceDataPosition> {
    init {
        require(sample >= 0 && third in 0..2)
    }

    override fun compareTo(other: VoiceDataPosition): Int =
        compareValuesBy(this, other, { it.sample }, { it.third })
}

enum class VoiceDataKind {
    PACKET,
    MESSAGE,
    UNSUPPORTED,
    LOCATION_REPORT,
}

enum class VoiceDataFormat {
    UNKNOWN,
    IPV4,
    MOTOROLA_TMS,
    ETSI_UDP_TEXT,
    BAOFENG_H_SMS,
    NMEA_RMC,
}

enum class VoiceDataReason {
    NONE,
    PACKET_FORMAT,
    SERVICE,
    CODING,
    FRAGMENTATION,
    APPLICATION,
    PROTECTED,
}

/**
 * Immutable data delivery, separate from voice calls. Only validated clear messages contain text.
 * first/last are observed burst ends. source carries RF/channel and optional reception-clock UTC;
 * transmittedUtcMillis is independently optional and absent for the current TMS profile. No raw
 * unknown/protected payload, key bytes, coordinate guesses or phone location are exposed.
 */
data class VoiceDataEvent(
    val kind: VoiceDataKind,
    val source: VoiceSource,
    val revision: Long,
    val nativeGeneration: Long,
    val inputGeneration: Long,
    val first: VoiceDataPosition,
    val last: VoiceDataPosition,
    val radio: Long?,
    val destination: Long?,
    val slot: Int?,
    val color: Int?,
    val inputKind: VoiceInputKind,
    val group: Boolean?,
    val dpf: Int?,
    val sap: Int?,
    val format: VoiceDataFormat,
    val protection: VoicePrivacy,
    val reason: VoiceDataReason,
    val validation: Int,
    val duplicate: Boolean = false,
    val ipId: Int? = null,
    val messageSequence: Int? = null,
    val transmittedUtcMillis: Long? = null,
    val text: String? = null,
    val sequence: Long = 0,
    val location: VoiceLocation? = null,
) {
    companion object {
        const val ABI_VERSION = 5
        const val MAX_TEXT_BYTES = 4096
        const val HEADER_CRC = 1
        const val PACKET_CRC = 2
        const val IPV4_CHECKSUM = 4
        const val UDP_CHECKSUM = 8
    }

    init {
        require(revision >= 0 && nativeGeneration >= 0 && inputGeneration >= 0 && sequence >= 0)
        require(first <= last && (radio == null || radio in 0..16777215))
        require(destination == null || destination in 0..16777215)
        require((radio == null) == (destination == null))
        require(slot == null || slot in 1..2)
        require(color == null || color in 0..15)
        require(dpf == null || dpf in 0..15)
        require(sap == null || sap in 0..15)
        require(validation in 0..31 && validation and HEADER_CRC != 0)
        require(ipId == null || ipId in 0..65535)
        require(messageSequence == null || messageSequence in 0..255)
        val complete = validation and (HEADER_CRC or PACKET_CRC) == (HEADER_CRC or PACKET_CRC)
        if (location != null) {
            require(
                complete && protection == VoicePrivacy.CLEAR && radio != null && destination != null
            )
            require(kind in listOf(VoiceDataKind.MESSAGE, VoiceDataKind.LOCATION_REPORT))
            require(transmittedUtcMillis == location.reportedUtcMillis)
        }
        if (kind == VoiceDataKind.LOCATION_REPORT) {
            require(location != null)
            if (
                format == VoiceDataFormat.NMEA_RMC &&
                    location.coordinateFormat == VoiceCoordinateFormat.NMEA_RMC
            )
                require(location.nmeaChecksumValid == (validation and 16 != 0))
        }
        if (kind == VoiceDataKind.MESSAGE) {
            require(
                complete &&
                    protection == VoicePrivacy.CLEAR &&
                    radio != null &&
                    destination != null &&
                    reason == VoiceDataReason.NONE
            )
            when (format) {
                VoiceDataFormat.MOTOROLA_TMS -> require(dpf == 2 && sap == 4)
                VoiceDataFormat.ETSI_UDP_TEXT -> require(dpf == 2 && sap == 3)
                VoiceDataFormat.BAOFENG_H_SMS -> require(dpf == 13 && sap == 10)
                else -> throw IllegalArgumentException("Uninterpreted payload must remain a packet")
            }
        }
        if (text != null) {
            require(
                complete &&
                    kind in
                        listOf(
                            VoiceDataKind.MESSAGE,
                            VoiceDataKind.PACKET,
                            VoiceDataKind.LOCATION_REPORT,
                        )
            )
            require(
                text.length <= MAX_TEXT_BYTES &&
                    text.toByteArray(Charsets.UTF_8).size <= MAX_TEXT_BYTES
            )
        }
        if (kind == VoiceDataKind.MESSAGE) require(!text.isNullOrEmpty())
    }

    // Diagnostic object rendering must not turn message content into an accidental log/export.
    override fun toString(): String =
        "VoiceDataEvent(kind=$kind, format=$format, protection=$protection, revision=$revision, sequence=$sequence)"
}

/** Current backend totals. Reset/retirement is separate from host lifetime queue counters. */
data class VoiceDataStats(
    val headers: Long = 0,
    val fecFailures: Long = 0,
    val headerCrcFailures: Long = 0,
    val packetCrcFailures: Long = 0,
    val malformed: Long = 0,
    val sequenceFailures: Long = 0,
    val incomplete: Long = 0,
    val timeouts: Long = 0,
    val unsupported: Long = 0,
    val packets: Long = 0,
    val messages: Long = 0,
    val duplicates: Long = 0,
    val nativeOutputDrops: Long = 0,
    val nativeDiscarded: Long = 0,
    val iqOutputDrops: Long = 0,
    val bridgeDiscarded: Long = 0,
) {
    operator fun plus(b: VoiceDataStats) =
        VoiceDataStats(
            headers + b.headers,
            fecFailures + b.fecFailures,
            headerCrcFailures + b.headerCrcFailures,
            packetCrcFailures + b.packetCrcFailures,
            malformed + b.malformed,
            sequenceFailures + b.sequenceFailures,
            incomplete + b.incomplete,
            timeouts + b.timeouts,
            unsupported + b.unsupported,
            packets + b.packets,
            messages + b.messages,
            duplicates + b.duplicates,
            nativeOutputDrops + b.nativeOutputDrops,
            nativeDiscarded + b.nativeDiscarded,
            iqOutputDrops + b.iqOutputDrops,
            bridgeDiscarded + b.bridgeDiscarded,
        )
}

/**
 * One integration-owned data consumer. Counters are host lifetime; events are current revision
 * only.
 */
data class VoiceDataEventBatch(
    val events: List<VoiceDataEvent>,
    val revision: Long,
    val source: VoiceSource?,
    val lostEvents: Long,
    val discardedEvents: Long,
    val rejectedEvents: Long,
)

data class VoiceDataSnapshot(
    val diagnostics: VoiceDataStats = VoiceDataStats(),
    val observedDiagnostics: VoiceDataStats = VoiceDataStats(),
    val queued: Int = 0,
    val highWater: Int = 0,
    val lostEvents: Long = 0,
    val discardedEvents: Long = 0,
    val rejectedEvents: Long = 0,
)
