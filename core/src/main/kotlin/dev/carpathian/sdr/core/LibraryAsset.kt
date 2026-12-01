package dev.carpathian.sdr.core

import java.io.File
import java.nio.file.Files
import java.time.*
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.UUID

enum class AssetKind {
    AUDIO,
    IQ,
}

data class AssetMetadata(
    val kind: AssetKind,
    val startedAt: Long,
    val durationS: Double,
    val freqHz: Long,
    val sampleRate: Int,
    val mode: String,
    val sizeBytes: Long,
    val source: String,
    val audioChannels: Int = 0,
    val receivedText: Boolean = false,
)

object LibraryFiles {
    private val stampFormat = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss-SSS", Locale.ROOT)
    private val native =
        Regex(
            "^Zare-(\\d{8}-\\d{6}-\\d{3})-(\\d+)Hz-(WFM|NFM|AM|USB|LSB)-(USB|TEST|REPLAY)(?:-.*)?\\.(wav|asdriq|sigmf)$"
        )

    fun label(value: String) = value.filter { it.isLetterOrDigit() || it in " _.-" }.trim().take(40)

    fun iqName(
        hz: Long,
        mode: DemodMode,
        simulated: Boolean,
        channel: String = "",
        now: Long = System.currentTimeMillis(),
        sigMf: Boolean = false,
    ): String {
        val stamp = stampFormat.format(Instant.ofEpochMilli(now).atOffset(ZoneOffset.UTC))
        return "Zare-$stamp-${hz}Hz-${mode}-${if(simulated) "TEST" else "USB"}-${label(channel).ifBlank {"IQ"}}-${UUID.randomUUID().toString().take(8)}.${if (sigMf) "sigmf" else "asdriq"}"
    }

    fun inspect(file: File): AssetMetadata {
        val match = native.matchEntire(file.name)
        val filenameTime =
            match?.groupValues?.get(1)?.let {
                runCatching {
                        LocalDateTime.parse(it, stampFormat)
                            .toInstant(ZoneOffset.UTC)
                            .toEpochMilli()
                    }
                    .getOrNull()
            }
        val source =
            match?.groupValues?.get(4)
                ?: if (file.name.startsWith("Imported-")) "IMPORT" else "UNKNOWN"
        return if (file.extension.lowercase(Locale.ROOT) == "wav") {
            val info = WavFile.inspect(file)
            AssetMetadata(
                AssetKind.AUDIO,
                info.receivedText?.startedAt ?: filenameTime ?: file.lastModified(),
                info.frames.toDouble() / info.sampleRate,
                info.receivedText?.hz
                    ?: match?.groupValues?.get(2)?.toLongOrNull()?.takeIf {
                        it in FrequencyInput.RADIO_RANGE_HZ
                    }
                    ?: 0,
                info.sampleRate,
                if (info.receivedText != null) "NFM" else match?.groupValues?.get(3) ?: "",
                file.length(),
                if (info.paintHint != null) "Synthetic" else info.receivedText?.source ?: source,
                info.channels,
                info.receivedText != null,
            )
        } else if (file.extension == "sigmf") {
            val recording = SigMfArchive.inspect(file).recording
            val first = recording.segments.first()
            AssetMetadata(
                AssetKind.IQ,
                first.time?.toEpochMilli() ?: filenameTime ?: file.lastModified(),
                recording.samples.toDouble() / recording.sampleRate,
                first.centerHz + recording.offsetHz,
                recording.sampleRate,
                recording.receiver?.mode?.name.orEmpty(),
                file.length(),
                if (recording.paintHint != null) "Synthetic" else source,
            )
        } else {
            require(file.extension.lowercase(Locale.ROOT) == "asdriq") {
                "Unsupported recording type"
            }
            val info = ReferenceIq.inspect(file)
            AssetMetadata(
                AssetKind.IQ,
                info.utcMillis,
                info.samples.toDouble() / info.config.sampleRate,
                info.config.frequencyHz + info.offsetHz,
                info.config.sampleRate,
                info.receiver?.mode?.name ?: "",
                file.length(),
                if (info.simulated) "TEST" else source,
            )
        }
    }

    /**
     * Resolve only the private recording roots, never paths from CSV, notes or untrusted DB edits.
     */
    fun resolve(root: File, path: String): File {
        val base = root.canonicalFile
        val file = File(base, path)
        require(!File(path).isAbsolute && path.split('/').none { it == ".." }) {
            "Invalid recording path"
        }
        require(
            !Files.isSymbolicLink(file.toPath()) && !Files.isSymbolicLink(file.parentFile.toPath())
        ) {
            "Recording links are not supported"
        }
        require(
            file.canonicalFile == file.absoluteFile &&
                file.canonicalFile.toPath().startsWith(base.toPath())
        ) {
            "Recording path leaves private storage"
        }
        require(
            path == "reference.asdriq" ||
                (file.parentFile == File(base, "audio") && file.extension == "wav") ||
                (file.parentFile == File(base, "iq") && file.extension in setOf("asdriq", "sigmf"))
        ) {
            "Not a managed recording"
        }
        return file
    }
}

data class LibraryItem(
    val id: String,
    val kind: AssetKind,
    val title: String,
    val path: String,
    val startedAt: Long,
    val durationS: Double,
    val freqHz: Long,
    val sampleRate: Int,
    val mode: String,
    val sizeBytes: Long,
    val notes: String = "",
    val source: String = "UNKNOWN",
    val error: String = "",
    val deletedAt: Long? = null,
    val channelId: String? = null,
    val satelliteId: String? = null,
    val channelName: String = "",
    val audioChannels: Int = 0,
)

enum class LibrarySort(val label: String) {
    NEWEST("Newest first"),
    OLDEST("Oldest first"),
    FREQUENCY("Frequency"),
    NAME("Name"),
}

data class LibraryFilter(
    val kind: AssetKind? = null,
    val trash: Boolean = false,
    val fromDate: LocalDate? = null,
    val toDate: LocalDate? = null,
    val fromHz: Long? = null,
    val toHz: Long? = null,
    val channelId: String? = null,
    val satelliteId: String? = null,
    val sort: LibrarySort = LibrarySort.NEWEST,
) {
    init {
        require(fromDate == null || toDate == null || fromDate <= toDate)
        require(fromHz == null || toHz == null || fromHz <= toHz)
    }

    fun apply(
        items: List<LibraryItem>,
        query: String,
        zone: ZoneId = ZoneId.systemDefault(),
    ): List<LibraryItem> {
        val tokens = fold(query).trim().split(Regex("\\s+"))
        val list =
            items.filter { item ->
                val date = Instant.ofEpochMilli(item.startedAt).atZone(zone).toLocalDate()
                val text =
                    fold(
                        "${item.title} ${item.notes} ${item.path.substringAfterLast('/')} ${item.mode} ${item.source} ${item.channelName} ${item.satelliteId.orEmpty()} $date"
                    )
                val mhz =
                    if (item.freqHz > 0) String.format(Locale.ROOT, "%.6f", item.freqHz / 1e6)
                    else ""
                (item.deletedAt != null) == trash &&
                    (kind == null || kind == item.kind) &&
                    (fromDate == null || date >= fromDate) &&
                    (toDate == null || date <= toDate) &&
                    (fromHz == null || item.freqHz >= fromHz) &&
                    (toHz == null || (item.freqHz > 0 && item.freqHz <= toHz)) &&
                    (channelId == null || item.channelId == channelId) &&
                    (satelliteId == null || item.satelliteId == satelliteId) &&
                    tokens.all {
                        it.isEmpty() ||
                            text.contains(it) ||
                            (mhz.isNotEmpty() &&
                                (mhz.startsWith(it.replace(',', '.')) ||
                                    item.freqHz.toString().startsWith(it)))
                    }
            }
        val comparator =
            when (sort) {
                LibrarySort.NEWEST -> compareByDescending<LibraryItem> { it.startedAt }
                LibrarySort.OLDEST -> compareBy { it.startedAt }
                LibrarySort.FREQUENCY ->
                    compareBy<LibraryItem> { if (it.freqHz > 0) it.freqHz else Long.MAX_VALUE }
                        .thenBy { it.startedAt }
                LibrarySort.NAME -> compareBy { fold(it.title) }
            }
        return list.sortedWith(comparator.thenBy { it.id })
    }
}
