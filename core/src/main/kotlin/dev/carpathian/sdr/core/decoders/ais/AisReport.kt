package dev.carpathian.sdr.core.decoders.ais

import kotlin.math.*

data class AisPosition(val latitude: Double, val longitude: Double)

data class AisDimensions(
    val bowMeters: Int?,
    val sternMeters: Int?,
    val portMeters: Int?,
    val starboardMeters: Int?,
) {
    val bowAtLeast
        get() = bowMeters == 511

    val sternAtLeast
        get() = sternMeters == 511

    val portAtLeast
        get() = portMeters == 63

    val starboardAtLeast
        get() = starboardMeters == 63
}

data class AisEta(val month: Int?, val day: Int?, val hour: Int?, val minute: Int?)

sealed interface AisReport {
    val mmsi: Int

    data class Dynamic(
        override val mmsi: Int,
        val messageType: Int,
        val position: AisPosition?,
        val speedKnots: Double?,
        val speedAtLeast: Boolean,
        val courseDegrees: Double?,
        val headingDegrees: Int?,
        val navigationStatus: Int?,
        val rateOfTurnRaw: Int?,
        val rateOfTurnDegPerMinute: Double?,
        val utcSecondRaw: Int,
        val highPositionAccuracy: Boolean,
    ) : AisReport

    data class Static(
        override val mmsi: Int,
        val messageType: Int,
        val part: Int?,
        val name: String? = null,
        val callsign: String? = null,
        val imoOrFlagStateNumber: Int? = null,
        val shipType: Int? = null,
        val dimensions: AisDimensions? = null,
        val destination: String? = null,
        val draughtMeters: Double? = null,
        val draughtAtLeast: Boolean = false,
        val eta: AisEta? = null,
        val mothershipMmsi: Int? = null,
    ) : AisReport

    data class Extended(val dynamic: Dynamic, val identity: Static) : AisReport {
        override val mmsi
            get() = dynamic.mmsi
    }

    data class Unsupported(override val mmsi: Int, val messageType: Int, val reason: String) :
        AisReport
}

object AisParser {
    fun parse(m: AisMessage): AisReport {
        val expected =
            when (m.type) {
                1,
                2,
                3,
                18 -> 168
                5 -> 424
                19 -> 312
                24 -> if (m.bitLength >= 40 && m.unsigned(38, 2) == 0) 160 else 168
                else -> null
            }
        if (expected == null)
            return AisReport.Unsupported(m.mmsi, m.type, "Message type not interpreted")
        if (
            m.bitLength != expected &&
                !(m.type == 24 && expected == 160 && m.bitLength == 168 && m.unsigned(160, 8) == 0)
        )
            return AisReport.Unsupported(m.mmsi, m.type, "Unsupported message length")
        return when (m.type) {
            1,
            2,
            3 -> dynamic(m, 50, 61, 89, 116, 128, 137, m.unsigned(38, 4), m.signed(42, 8))
            18 -> dynamic(m, 46, 57, 85, 112, 124, 133, null, null)
            19 ->
                AisReport.Extended(
                    dynamic(m, 46, 57, 85, 112, 124, 133, null, null),
                    AisReport.Static(
                        m.mmsi,
                        19,
                        null,
                        name = m.text(143, 20).nonempty(),
                        shipType = m.unsigned(263, 8).nonzero(),
                        dimensions = dimensions(m, 271),
                    ),
                )
            5 -> {
                val draught = m.unsigned(294, 8)
                AisReport.Static(
                    m.mmsi,
                    5,
                    null,
                    m.text(112, 20).nonempty(),
                    m.text(70, 7).nonempty(),
                    m.unsigned(40, 30).takeIf { it >= 1_000_000 },
                    m.unsigned(232, 8).nonzero(),
                    dimensions(m, 240),
                    m.text(302, 20).nonempty(),
                    draught.nonzero()?.div(10.0),
                    draught == 255,
                    AisEta(
                        m.unsigned(274, 4).takeIf { it in 1..12 },
                        m.unsigned(278, 5).takeIf { it in 1..31 },
                        m.unsigned(283, 5).takeIf { it in 0..23 },
                        m.unsigned(288, 6).takeIf { it in 0..59 },
                    ),
                )
            }
            else ->
                when (val part = m.unsigned(38, 2)) {
                    0 -> AisReport.Static(m.mmsi, 24, part, name = m.text(40, 20).nonempty())
                    1 -> {
                        val auxiliary = m.mmsi in 980_000_000..989_999_999
                        AisReport.Static(
                            m.mmsi,
                            24,
                            part,
                            callsign = m.text(90, 7).nonempty(),
                            shipType = m.unsigned(40, 8).nonzero(),
                            dimensions = if (auxiliary) null else dimensions(m, 132),
                            mothershipMmsi =
                                if (auxiliary) m.unsigned(132, 30).takeIf { it in 1..999_999_999 }
                                else null,
                        )
                    }
                    else -> AisReport.Unsupported(m.mmsi, 24, "Reserved part number")
                }
        }
    }

    private fun Int.nonzero(): Int? = takeIf { it != 0 }

    private fun String.nonempty(): String? = takeIf { it.isNotEmpty() }

    private fun dimensions(m: AisMessage, start: Int) =
        AisDimensions(
            m.unsigned(start, 9).nonzero(),
            m.unsigned(start + 9, 9).nonzero(),
            m.unsigned(start + 18, 6).nonzero(),
            m.unsigned(start + 24, 6).nonzero(),
        )

    private fun dynamic(
        m: AisMessage,
        speedAt: Int,
        lonAt: Int,
        latAt: Int,
        courseAt: Int,
        headingAt: Int,
        secondAt: Int,
        status: Int?,
        rot: Int?,
    ): AisReport.Dynamic {
        val lon = m.signed(lonAt, 28) / 600000.0
        val lat = m.signed(latAt, 27) / 600000.0
        val speed = m.unsigned(speedAt, 10)
        val course = m.unsigned(courseAt, 12)
        val heading = m.unsigned(headingAt, 9)
        val rotation = rot?.takeIf { it != -128 }
        return AisReport.Dynamic(
            m.mmsi,
            m.type,
            if (lon in -180.0..180.0 && lat in -90.0..90.0) AisPosition(lat, lon) else null,
            speed.takeIf { it != 1023 }?.div(10.0),
            speed == 1022,
            course.takeIf { it < 3600 }?.div(10.0),
            heading.takeIf { it < 360 },
            status?.takeIf { it != 15 && it != 13 },
            rotation,
            rotation
                ?.takeIf { abs(it) < 127 }
                ?.let { sign(it.toDouble()) * (abs(it) / 4.733).pow(2) },
            m.unsigned(secondAt, 6),
            m.unsigned(speedAt + 10, 1) != 0,
        )
    }
}
