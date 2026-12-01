package dev.carpathian.sdr.core.satellite

import com.google.gson.JsonParser
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset

/** Bounded all-or-nothing parser. Callers commit only after the whole import validates. */
object OrbitImport {
    const val MAX_BYTES = 1_000_000
    const val MAX_SATELLITES = 256

    fun parse(text: String, source: String, retrieved: Instant): List<OrbitElements> {
        require(text.toByteArray(Charsets.UTF_8).size <= MAX_BYTES) { "Orbit import exceeds 1 MB" }
        val rows =
            if (text.trimStart().startsWith("[")) parseJson(text, source, retrieved)
            else parseTle(text, source, retrieved)
        require(rows.isNotEmpty() && rows.size <= MAX_SATELLITES) {
            "Import must contain 1–256 satellites"
        }
        require(rows.map { it.catalogNumber }.distinct().size == rows.size) {
            "Duplicate catalogue number"
        }
        rows.forEach { SatelliteOrbit(it).teme(Instant.parse(it.epochUtc)) }
        return rows
    }

    private fun parseJson(text: String, source: String, retrieved: Instant): List<OrbitElements> {
        val array = JsonParser.parseString(text).asJsonArray
        require(array.size() in 1..MAX_SATELLITES)
        return array.map { item ->
            val o = item.asJsonObject
            fun s(key: String) =
                o.get(key)?.takeUnless { it.isJsonNull }?.asString ?: error("Missing $key")
            fun n(key: String) = s(key).toDouble().also { require(it.isFinite()) }
            fun optional(key: String) = o.get(key)?.takeUnless { it.isJsonNull }?.asDouble ?: 0.0
            for ((key, expected) in
                listOf(
                    "CENTER_NAME" to "EARTH",
                    "REF_FRAME" to "TEME",
                    "TIME_SYSTEM" to "UTC",
                    "MEAN_ELEMENT_THEORY" to "SGP4",
                )) require(!o.has(key) || s(key) == expected) { "Unsupported $key" }
            val epoch =
                s("EPOCH").let {
                    if (it.endsWith("Z")) Instant.parse(it)
                    else LocalDateTime.parse(it).toInstant(ZoneOffset.UTC)
                }
            OrbitElements(
                s("NORAD_CAT_ID").toInt(),
                o.get("OBJECT_NAME")
                    ?.takeUnless { it.isJsonNull }
                    ?.asString
                    ?.takeIf { it.isNotBlank() } ?: s("NORAD_CAT_ID"),
                epoch.toString(),
                n("MEAN_MOTION"),
                n("ECCENTRICITY"),
                n("INCLINATION"),
                n("RA_OF_ASC_NODE"),
                n("ARG_OF_PERICENTER"),
                n("MEAN_ANOMALY"),
                n("BSTAR"),
                source,
                retrieved.toString(),
                optional("MEAN_MOTION_DOT"),
                optional("MEAN_MOTION_DDOT"),
            )
        }
    }

    private fun parseTle(text: String, source: String, retrieved: Instant): List<OrbitElements> {
        val lines = text.lineSequence().map { it.trimEnd() }.filter { it.isNotBlank() }.toList()
        val result = mutableListOf<OrbitElements>()
        var i = 0
        while (i < lines.size) {
            require(result.size < MAX_SATELLITES)
            val name = if (lines[i].startsWith("1 ")) null else lines[i++].removePrefix("0 ").trim()
            require(i + 1 < lines.size) { "Incomplete TLE" }
            val a = lines[i++]
            val b = lines[i++]
            fun validate(line: String, prefix: String) {
                require(line.length == 69 && line.startsWith(prefix)) {
                    "TLE must contain two 69-character lines"
                }
                val checksum =
                    line.take(68).sumOf {
                        if (it.isDigit()) it.digitToInt() else if (it == '-') 1 else 0
                    } % 10
                require(line[68].isDigit() && checksum == line[68].digitToInt()) {
                    "TLE checksum mismatch"
                }
            }
            validate(a, "1 ")
            validate(b, "2 ")
            val cat = a.substring(2, 7).trim().toInt()
            require(cat == b.substring(2, 7).trim().toInt()) { "TLE identities differ" }
            val tle = org.orekit.propagation.analytical.tle.TLE(a, b, OrbitTime.scales.utc)
            val yy = a.substring(18, 20).toInt()
            val year = if (yy >= 57) 1900 + yy else 2000 + yy
            val day = a.substring(20, 32).trim().toBigDecimal()
            require(
                day >= java.math.BigDecimal.ONE &&
                    day < (java.time.Year.of(year).length() + 1).toBigDecimal()
            )
            val epoch =
                java.time.LocalDate.of(year, 1, 1)
                    .atStartOfDay()
                    .toInstant(ZoneOffset.UTC)
                    .plusNanos(
                        (day - java.math.BigDecimal.ONE)
                            .multiply(86400000000000L.toBigDecimal())
                            .longValueExact()
                    )
            result +=
                OrbitElements(
                    cat,
                    name ?: cat.toString(),
                    epoch.toString(),
                    tle.meanMotion * 86400 / (2 * Math.PI),
                    tle.e,
                    Math.toDegrees(tle.i),
                    Math.toDegrees(tle.raan),
                    Math.toDegrees(tle.perigeeArgument),
                    Math.toDegrees(tle.meanAnomaly),
                    tle.bStar,
                    source,
                    retrieved.toString(),
                )
        }
        return result
    }
}
