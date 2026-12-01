package dev.carpathian.sdr.core.signalid

import com.google.gson.Strictness
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.StringReader
import kotlin.math.*

data class CatalogRange(val low: Double, val high: Double) {
    fun contains(value: Double) = value in low..high
}

data class CatalogEntry(
    val id: String,
    val name: String,
    val modulation: String?,
    val bandwidthHz: CatalogRange?,
    val symbolRateBd: Double?,
    val frequenciesHz: List<CatalogRange>,
    val repeatMs: Double?,
    val reference: String?,
)

data class SignalCatalog(val title: String, val revision: String, val entries: List<CatalogEntry>)

/** Versioned metadata only. No arbitrary executable, database SQL, media or external fetch. */
object SignalCatalogFile {
    const val MAX_BYTES = 2 * 1024 * 1024
    const val MAX_ENTRIES = 2048
    const val FORMAT = "zare-signal-catalog"
    const val VERSION = 1

    fun readBytes(input: InputStream): ByteArray {
        val bytes = ByteArrayOutputStream()
        val chunk = ByteArray(8192)
        while (true) {
            val count = input.read(chunk)
            if (count < 0) break
            require(bytes.size() <= MAX_BYTES - count) { "Signal database exceeds 2 MiB" }
            bytes.write(chunk, 0, count)
        }
        return bytes.toByteArray()
    }

    fun parse(bytes: ByteArray): SignalCatalog {
        require(bytes.size in 1..MAX_BYTES) { "Signal database is empty or exceeds 2 MiB" }
        val text = bytes.decodeToString(throwOnInvalidSequence = true).removePrefix("\uFEFF")
        return JsonReader(StringReader(text)).use { r ->
            r.strictness = Strictness.STRICT
            var format: String? = null
            var version: Double? = null
            var title: String? = null
            var revision: String? = null
            var entries: List<CatalogEntry>? = null
            r.fields { field ->
                when (field) {
                    "format" -> format = r.text(64)
                    "version" -> version = r.number(1.0, 1000.0)
                    "title" -> title = r.text(120)
                    "revision" -> revision = r.text(64)
                    "entries" -> entries = r.items(MAX_ENTRIES) { r.entry() }
                    else -> error("Unknown signal database field: $field")
                }
            }
            require(r.peek() == JsonToken.END_DOCUMENT) { "Unexpected data after signal database" }
            require(format == FORMAT && version == VERSION.toDouble()) {
                "Unsupported signal database format or version"
            }
            val rows = requireNotNull(entries) { "Missing signal entries" }
            require(rows.isNotEmpty()) { "Signal database has no entries" }
            require(rows.map { it.id }.toSet().size == rows.size) { "Duplicate signal ID" }
            SignalCatalog(
                requireNotNull(title) { "Missing database title" },
                requireNotNull(revision) { "Missing database revision" },
                rows,
            )
        }
    }

    private fun JsonReader.entry(): CatalogEntry {
        var id: String? = null
        var name: String? = null
        var modulation: String? = null
        var bandwidth: CatalogRange? = null
        var baud: Double? = null
        var frequencies = emptyList<CatalogRange>()
        var period: Double? = null
        var reference: String? = null
        fields { field ->
            when (field) {
                "id" -> id = text(80)
                "name" -> name = text(120)
                "modulation" -> modulation = text(30).uppercase(java.util.Locale.ROOT)
                "bandwidthHz" -> bandwidth = range(0.1, 100_000_000.0)
                "symbolRateBd" -> baud = number(0.01, 20_000_000.0)
                "frequenciesHz" -> frequencies = items(32) { range(1.0, 100_000_000_000.0) }
                "repeatMs" -> period = number(0.01, 86_400_000.0)
                "reference" -> reference = text(320)
                else -> error("Unknown signal entry field: $field")
            }
        }
        val key = requireNotNull(id) { "Missing signal ID" }
        require(key.matches(Regex("[A-Za-z0-9._-]+"))) { "Invalid signal ID" }
        require(bandwidth != null || baud != null || modulation != null || period != null) {
            "Signal $key has no physical characteristics"
        }
        return CatalogEntry(
            key,
            requireNotNull(name) { "Missing signal name" },
            modulation,
            bandwidth,
            baud,
            frequencies,
            period,
            reference,
        )
    }

    private inline fun JsonReader.fields(read: (String) -> Unit) {
        beginObject()
        val seen = HashSet<String>()
        while (hasNext()) {
            val name = nextName()
            require(name.length <= 64 && seen.add(name)) { "Duplicate or invalid database field" }
            read(name)
        }
        endObject()
    }

    private inline fun <T> JsonReader.items(max: Int, item: () -> T): List<T> {
        beginArray()
        val out = ArrayList<T>()
        while (hasNext()) {
            require(out.size < max) { "Too many database entries or ranges" }
            out += item()
        }
        endArray()
        return out.toList()
    }

    private fun JsonReader.text(max: Int): String {
        require(peek() == JsonToken.STRING) { "Expected a text value" }
        val value = nextString().trim()
        require(value.isNotEmpty() && value.length <= max && value.none { it.isISOControl() }) {
            "Invalid database text"
        }
        return value
    }

    private fun JsonReader.number(min: Double, max: Double): Double {
        require(peek() == JsonToken.NUMBER) { "Expected a numeric value" }
        return nextDouble().also {
            require(it.isFinite() && it in min..max) { "Invalid numeric value" }
        }
    }

    private fun JsonReader.range(min: Double, max: Double): CatalogRange {
        val bounds = items(2) { number(min, max) }
        require(bounds.size == 2 && bounds[0] <= bounds[1]) { "Invalid numeric range" }
        return CatalogRange(bounds[0], bounds[1])
    }
}

data class CatalogMatch(val entry: CatalogEntry, val evidence: List<String>)

/**
 * A descriptive, deterministic shortlist, never a protocol proof or a decoder action. Unknown
 * measurements contribute nothing. The selected receiver width is never treated as measured OBW.
 */
object SignalCatalogMatcher {
    private val binaryCompatible = setOf("2FSK", "FSK", "GFSK", "GMSK", "MSK")
    private val incompatibleWithBinary =
        setOf(
            "OOK",
            "ASK",
            "AFSK",
            "4FSK",
            "8FSK",
            "9FSK",
            "65FSK",
            "MFSK",
            "PSK",
            "BPSK",
            "QPSK",
            "QAM",
            "OFDM",
            "CSS",
        )

    fun match(
        catalog: SignalCatalog,
        features: SignalFeatures,
        targetHz: Long,
        rate: Int,
        selectedWidth: Int,
        limit: Int = 5,
    ): List<CatalogMatch> {
        if (features.count == 0 || features.family == "No signal observed") return emptyList()
        val binary = features.family.contains("two-level FSK-like")
        val baud = features.baud?.takeIf { binary && it.isFinite() && it > 0 }
        val period = features.spacingMs?.takeIf { features.repeating && it.isFinite() && it > 0 }
        // The existing narrow OBW estimator has 500 Hz bins; the wide box uses 2048
        // original-rate FFT bins. Avoid claiming a narrow match below two measured bins.
        val resolution = if (selectedWidth > 40000) rate / 2048.0 else 500.0
        val bandwidth =
            features.occupiedHz?.takeIf {
                it.isFinite() && it >= 2 * resolution && it < selectedWidth * .95
            }
        return catalog.entries
            .mapNotNull { e ->
                val evidence = mutableListOf<String>()
                var score = 0
                var measured = 0
                val expected = e.bandwidthHz
                if (bandwidth != null && expected != null && expected.high >= 2 * resolution) {
                    val tolerance = max(resolution, expected.high * .20)
                    if (
                        bandwidth < expected.low - tolerance ||
                            bandwidth > expected.high + tolerance
                    )
                        return@mapNotNull null
                    evidence += "occupied bandwidth"
                    score += 3
                    measured++
                }
                if (binary && e.modulation in binaryCompatible) {
                    evidence += "two-level FSK-like modulation"
                    score += 3
                    measured++
                } else if (binary && e.modulation in incompatibleWithBinary) {
                    return@mapNotNull null
                }
                if (
                    baud != null &&
                        e.symbolRateBd != null &&
                        (e.modulation == null || e.modulation in binaryCompatible)
                ) {
                    if (abs(baud - e.symbolRateBd) > e.symbolRateBd * .12) return@mapNotNull null
                    evidence += "estimated symbol rate"
                    score += 5
                    measured++
                }
                if (
                    period != null &&
                        e.repeatMs != null &&
                        abs(period - e.repeatMs) <= max(2.0, e.repeatMs * .12)
                ) {
                    evidence += "burst interval"
                    score += 2
                    measured++
                }
                val contextTolerance = max(500.0, rate / 2048.0)
                if (
                    e.frequenciesHz.any {
                        it.contains(targetHz.toDouble()) ||
                            (it.low == it.high && abs(targetHz - it.low) <= contextTolerance)
                    }
                ) {
                    evidence += "frequency context"
                    score++
                }
                // Do not show frequency-only, single-feature, or wholly unmeasured guesses.
                if (measured == 0 || evidence.size < 2) null else score to CatalogMatch(e, evidence)
            }
            .sortedWith(
                compareByDescending<Pair<Int, CatalogMatch>> { it.first }
                    .thenBy { it.second.entry.id }
            )
            .take(limit.coerceIn(0, 10))
            .map { it.second }
    }
}
