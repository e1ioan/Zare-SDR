package dev.carpathian.sdr.core

import java.math.BigDecimal
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.util.Locale

/** Portable six-column CSV. Parsing/planning never writes storage or changes the receiver. */
object ChannelCsv {
    const val MAX_BYTES = 8 * 1024 * 1024
    const val MAX_ROWS = 10000
    val headers = listOf("Name", "Frequency_Hz", "Mode", "Bandwidth_Hz", "Zones", "Notes")

    data class Row(
        val record: Int,
        val name: String,
        val freqHz: Long,
        val mode: DemodMode,
        val bandwidthHz: Int,
        val zones: List<String>,
        val notes: String,
    ) {
        val key
            get() = Key(zoneKey(name), freqHz, mode)
    }

    data class Key(val name: String, val hz: Long, val mode: DemodMode)

    data class Issue(val record: Int, val reason: String)

    data class Document(
        val format: String,
        val rows: List<Row>,
        val issues: List<Issue>,
        val total: Int,
    )

    enum class Policy(val label: String) {
        SKIP("Skip"),
        UPDATE("Update"),
        KEEP_BOTH("Keep both"),
    }

    data class Operation(val row: Row, val existingId: String?)

    data class Plan(
        val operations: List<Operation>,
        val duplicates: Int,
        val ambiguous: Int,
        val skipped: Int,
    ) {
        val added
            get() = operations.count { it.existingId == null }

        val updated
            get() = operations.size - added
    }

    fun plan(document: Document, catalog: ChannelCatalog, policy: Policy): Plan {
        val existing = catalog.channels.groupBy { Key(zoneKey(it.name), it.freqHz, it.mode) }
        var duplicates = 0
        var ambiguous = 0
        var skipped = 0
        val operations =
            document.rows.mapNotNull { row ->
                val matches = existing[row.key].orEmpty()
                if (matches.isNotEmpty()) duplicates++
                if (matches.size > 1) ambiguous++
                when {
                    matches.isEmpty() || policy == Policy.KEEP_BOTH -> Operation(row, null)
                    policy == Policy.SKIP -> {
                        skipped++
                        null
                    }
                    matches.size == 1 -> Operation(row, matches.single().id)
                    else -> {
                        skipped++
                        null
                    }
                }
            }
        return Plan(operations, duplicates, ambiguous, skipped)
    }

    fun encode(channels: List<Channel>, catalog: ChannelCatalog): ByteArray {
        require(channels.size <= MAX_ROWS) { "Export at most $MAX_ROWS channels at a time" }
        val names = catalog.zones.associate { it.id to it.name }
        val memberships = catalog.links.groupBy { it.channelId }
        val text =
            buildString {
                    append(headers.joinToString(","))
                    append("\r\n")
                    channels.forEach { c ->
                        val zones =
                            memberships[c.id]
                                .orEmpty()
                                .mapNotNull { names[it.zoneId] }
                                .sortedBy { zoneKey(it) }
                        append(
                            listOf(
                                    c.name,
                                    c.freqHz.toString(),
                                    c.mode.name,
                                    c.bandwidthHz.toString(),
                                    zones.joinToString(";"),
                                    c.notes,
                                )
                                .joinToString(",", transform = ::quote)
                        )
                        append("\r\n")
                        require(length <= MAX_BYTES) {
                            "CSV exceeds 8 MiB; export a smaller selection"
                        }
                    }
                }
                .toByteArray(Charsets.UTF_8)
        require(text.size <= MAX_BYTES) { "CSV exceeds 8 MiB; export a smaller selection" }
        return text
    }

    private fun quote(s: String) =
        if (s.any { it in ",\"\r\n" }) "\"" + s.replace("\"", "\"\"") + "\"" else s

    fun decode(bytes: ByteArray): Document {
        require(bytes.size <= MAX_BYTES) { "CSV exceeds 8 MiB" }
        val text =
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes))
                .toString()
                .removePrefix("\uFEFF")
        val records = records(text)
        require(records.isNotEmpty()) { "CSV is empty" }
        val header = records.first().map { it.trim().lowercase(Locale.ROOT) }
        require(header.distinct().size == header.size) { "CSV has duplicate column headers" }
        val native = headers.map { it.lowercase(Locale.ROOT) }.all { it in header }
        val chirp = listOf("location", "name", "frequency", "mode").all { it in header }
        require(native || chirp) {
            "Expected Zare CSV (Name,Frequency_Hz,Mode,Bandwidth_Hz,Zones,Notes) or CHIRP CSV headers"
        }
        val rows = mutableListOf<Row>()
        val issues = mutableListOf<Issue>()
        val seen = hashSetOf<Key>()
        records.drop(1).forEachIndexed { index, values ->
            val record = index + 2
            try {
                require(values.size == header.size) {
                    "Expected ${header.size} columns, found ${values.size}"
                }
                fun get(name: String) = header.indexOf(name).let { if (it >= 0) values[it] else "" }
                val name = get("name").trim()
                val modeText = get("mode").trim().uppercase(Locale.ROOT)
                val mode =
                    if (!native && modeText == "FM") DemodMode.NFM
                    else
                        runCatching { DemodMode.valueOf(modeText) }
                            .getOrElse { error("Unsupported mode '$modeText'") }
                val hz =
                    if (native) {
                        val value = get("frequency_hz").trim()
                        require(value.matches(Regex("[0-9]+"))) {
                            "Frequency_Hz must be integer Hz"
                        }
                        value.toLong()
                    } else {
                        val value = get("frequency").trim()
                        require(value.matches(Regex("[0-9]+(\\.[0-9]+)?"))) {
                            "CHIRP Frequency must be MHz with a decimal point"
                        }
                        BigDecimal(value).multiply(BigDecimal(1000000)).longValueExact()
                    }
                val width =
                    if (native) get("bandwidth_hz").trim().toInt()
                    else
                        when (mode) {
                            DemodMode.NFM -> if (modeText == "FM") 25000 else 12500
                            DemodMode.WFM -> 200000
                            DemodMode.AM -> 10000
                            else -> 2800
                        }
                require(width in Channel.widths(mode)) { "Unsupported $mode bandwidth: $width Hz" }
                val zones =
                    if (native)
                        get("zones")
                            .split(';')
                            .filter { it.isNotBlank() }
                            .map(::validZoneName)
                            .distinctBy(::zoneKey)
                    else emptyList()
                require(zones.size <= 100) { "At most 100 zones per channel" }
                val notes = if (native) get("notes") else get("comment")
                Channel("validation", name, hz, mode, width, notes)
                val row = Row(record, name, hz, mode, width, zones, notes)
                require(seen.add(row.key)) {
                    "Repeated name/frequency/mode in this file; first occurrence is used"
                }
                rows += row
            } catch (e: Exception) {
                issues += Issue(record, (e.message ?: "Invalid channel").take(200))
            }
        }
        return Document(if (native) "Zare" else "CHIRP", rows, issues, records.size - 1)
    }

    /** Strict RFC-style comma CSV: quoted commas/newlines/doubled quotes; CRLF/LF/CR. */
    private fun records(text: String): List<List<String>> {
        require('\u0000' !in text) { "CSV contains NUL bytes; use UTF-8" }
        val out = mutableListOf<List<String>>()
        var row = mutableListOf<String>()
        val field = StringBuilder()
        var quoted = false
        var closed = false
        var started = false
        var i = 0
        fun finishField() {
            row += field.toString()
            field.setLength(0)
            closed = false
            started = false
            require(row.size <= 64) { "Too many CSV columns" }
        }
        fun finishRow() {
            finishField()
            if (row.any { it.isNotBlank() }) out += row
            row = mutableListOf()
            require(out.size <= MAX_ROWS + 1) { "At most $MAX_ROWS CSV channels" }
        }
        while (i < text.length) {
            val c = text[i++]
            if (quoted) {
                if (c == '"') {
                    if (i < text.length && text[i] == '"') {
                        field.append('"')
                        i++
                    } else {
                        quoted = false
                        closed = true
                    }
                } else field.append(c)
            } else
                when (c) {
                    '"' -> {
                        require(!started && !closed) {
                            "Unexpected quote in CSV record ${out.size+1}"
                        }
                        quoted = true
                        started = true
                    }
                    ',' -> finishField()
                    '\r',
                    '\n' -> {
                        if (c == '\r' && i < text.length && text[i] == '\n') i++
                        finishRow()
                    }
                    else -> {
                        require(!closed) {
                            "Unexpected text after closing quote in record ${out.size+1}"
                        }
                        field.append(c)
                        started = true
                    }
                }
            require(field.length <= 10000) { "CSV field exceeds 10000 characters" }
        }
        require(!quoted) { "Unclosed quoted field" }
        if (started || closed || field.isNotEmpty() || row.isNotEmpty()) finishRow()
        return out
    }
}
