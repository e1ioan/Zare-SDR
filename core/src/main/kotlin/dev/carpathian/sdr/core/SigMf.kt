package dev.carpathian.sdr.core

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.Strictness
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import dev.carpathian.sdr.core.textpaint.PaintHint
import dev.carpathian.sdr.core.textpaint.PaintTarget
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.InputStream
import java.io.OutputStream
import java.io.StringReader
import java.time.Instant

/** Lossless I/O for a single SigMF dataset. File ownership and pacing belong to the caller. */
object SigMf {
    private const val MAX_METADATA_BYTES = 1_048_576
    private const val MAX_SEGMENTS = 4096
    internal const val REPLAY_BLOCK_COMPLEX = 4096
    private val datatypes = mapOf(
        SampleFormat.CU8 to "cu8",
        SampleFormat.CS16_LE to "ci16_le",
        SampleFormat.CF32_LE to "cf32_le",
    )

    data class Segment(
        val sampleStart: Long,
        val globalIndex: Long,
        val centerHz: Long,
        val gapReason: String? = null,
        val time: Instant? = null,
        val usableBandwidthHz: Int? = null,
        val adcResolution: String? = null,
    )

    @ConsistentCopyVisibility
    data class Recording internal constructor(
        val format: SampleFormat,
        val sampleRate: Int,
        val samples: Long,
        val segments: List<Segment>,
        val hardware: String?,
        val recorder: String?,
        val receiver: ReceiverSettings? = null,
        val offsetHz: Int = 0,
        val sourceId: String? = null,
        val segmentId: String? = null,
        val m17EncryptedStreamObserved: Boolean = false,
        val paintHint: PaintHint? = null,
    ) {
        init {
            require(listOf(sourceId, segmentId).all { it == null || (it.isNotBlank() && it.length <= 128) })
            require(sampleRate > 0 && samples > 0 && segments.size in 1..MAX_SEGMENTS)
            require(segments.first().sampleStart == 0L)
            require(receiver != null || offsetHz == 0)
            val margin = if (receiver?.mode == DemodMode.NFM) 8_000 else 125_000
            require(kotlin.math.abs(offsetHz.toLong()) <= (sampleRate / 2 - margin).coerceAtLeast(0))
            segments.forEachIndexed { i, segment ->
                val end = segments.getOrNull(i + 1)?.sampleStart ?: samples
                require(segment.sampleStart in 0 until samples && end in (segment.sampleStart + 1)..samples)
                require(segment.usableBandwidthHz == null || segment.usableBandwidthHz in 1..sampleRate)
                require(segment.adcResolution == null || segment.adcResolution.length in 1..64)
                require(segment.centerHz in 1..1_000_000_000_000L && segment.globalIndex >= 0)
                val through = Math.addExact(segment.globalIndex, end - segment.sampleStart)
                segments.getOrNull(i + 1)?.let { require(it.globalIndex >= through) {
                    "SigMF source sample indices overlap"
                } }
            }
        }
    }

    /** Call on the disk worker while it owns the block. No conversion or retained IQ buffers. */
    class Writer(
        private val dataset: OutputStream,
        private val format: SampleFormat,
        private val sampleRate: Int,
        private val hardware: String? = null,
        private val recorder: String? = null,
        private val receiver: ReceiverSettings? = null,
        private val offsetHz: Int = 0,
        private val sourceId: String? = null,
        private val segmentId: String? = null,
        private val capabilities: Capabilities? = null,
    ) {
        private val segments = mutableListOf<Segment>()
        private var stored = 0L
        private var nextGlobal = 0L

        init { require(sampleRate > 0) }

        fun write(block: BorrowedIqBlock, centerHz: Long, time: Instant? = null) {
            require(block.format == format) { "SigMF datatype changed during recording" }
            require(centerHz in 1..1_000_000_000_000L)
            val previous = segments.lastOrNull()
            require(previous == null || block.firstComplexSample >= nextGlobal) {
                "SigMF source sample indices went backwards"
            }
            val through = Math.addExact(block.firstComplexSample, block.complexCount.toLong())
            val storedThrough = Math.addExact(stored, block.complexCount.toLong())
            val reason = block.discontinuity ?: when {
                previous == null -> null
                nextGlobal != block.firstComplexSample -> "Source sample gap"
                previous.centerHz != centerHz -> "Hardware retune"
                else -> null
            }
            val boundary = previous == null || reason != null || previous.centerHz != centerHz
            require(!boundary || segments.size < MAX_SEGMENTS) { "Too many SigMF capture segments" }
            dataset.write(block.bytes, 0, block.byteCount)
            if (boundary) {
                val mode = capabilities?.modeFor(RadioConfig(centerHz, sampleRate))
                segments.add(Segment(stored, block.firstComplexSample, centerHz, reason, time,
                    mode?.usableBandwidthHz, mode?.adcResolution()))
            }
            stored = storedThrough
            nextGlobal = through
        }

        private var protectedM17 = false

        /** Match an admitted decoder observation to saved IQ on the original source clock. */
        fun markM17EncryptedSample(globalSample: Long): Boolean {
            val pos = segments.binarySearchBy(globalSample) { it.globalIndex }
            val index = if (pos < 0) -pos - 2 else pos
            if (index < 0) return false
            val segment = segments[index]
            val length = (segments.getOrNull(index + 1)?.sampleStart ?: stored) - segment.sampleStart
            if (globalSample - segment.globalIndex !in 0 until length) return false
            protectedM17 = true
            return true
        }

        /** Publish the metadata only after the caller has successfully finalized the dataset. */
        fun recording(): Recording =
            Recording(format, sampleRate, stored, segments.toList(), hardware, recorder, receiver, offsetHz, sourceId, segmentId, protectedM17)
    }

    fun writeMetadata(output: OutputStream, recording: Recording) {
        val global = JsonObject().apply {
            addProperty("core:version", "1.2.5")
            addProperty("core:datatype", datatypes.getValue(recording.format))
            addProperty("core:sample_rate", recording.sampleRate)
            recording.paintHint?.let { addProperty("zare:spectrogram", it.encode()) }
            recording.sourceId?.let { addProperty("zare:source_id", it) }
            recording.segmentId?.let { addProperty("zare:segment_id", it) }
            recording.hardware?.let { addProperty("core:hw", it) }
            recording.recorder?.let { addProperty("core:recorder", it) }
            recording.receiver?.let { receiver ->
                add("zare:receiver", JsonObject().apply {
                    addProperty("mode", receiver.mode.name)
                    addProperty("nfmBandwidthHz", receiver.nfmBandwidthHz)
                    addProperty("amBandwidthHz", receiver.amBandwidthHz)
                    addProperty("ssbBandwidthHz", receiver.ssbBandwidthHz)
                    addProperty("squelchEnabled", receiver.squelchEnabled)
                    addProperty("squelchDbfs", receiver.squelchDbfs)
                    addProperty("amAgc", receiver.amAgc)
                    addProperty("offsetHz", recording.offsetHz)
                })
            }
            if (recording.m17EncryptedStreamObserved) addProperty("zare:m17_encrypted_stream_observed", true)
            if (recording.m17EncryptedStreamObserved || recording.paintHint != null || recording.sourceId != null || recording.segmentId != null || recording.receiver != null || recording.segments.any { it.gapReason != null || it.usableBandwidthHz != null || it.adcResolution != null }) {
                val extension = JsonObject().apply {
                    addProperty("name", "zare")
                    addProperty("version", "1.0.0")
                    addProperty("optional", true)
                }
                add("core:extensions", JsonArray().apply { add(extension) })
            }
        }
        val captures = JsonArray()
        for (segment in recording.segments) captures.add(JsonObject().apply {
            addProperty("core:sample_start", segment.sampleStart)
            addProperty("core:global_index", segment.globalIndex)
            addProperty("core:frequency", segment.centerHz)
            segment.gapReason?.let { addProperty("zare:gap_reason", it) }
            segment.usableBandwidthHz?.let { addProperty("zare:usable_bandwidth", it) }
            segment.adcResolution?.let { addProperty("zare:adc_resolution", it) }
            segment.time?.let { addProperty("core:datetime", it.toString()) }
        })
        val bytes = JsonObject().apply {
            add("global", global)
            add("captures", captures)
            add("annotations", JsonArray())
        }.toString().toByteArray(Charsets.UTF_8)
        require(bytes.size <= MAX_METADATA_BYTES) { "SigMF metadata exceeds the size limit" }
        output.write(bytes)
    }

    fun readMetadata(input: InputStream, datasetBytes: Long): Recording {
        val metadata = ByteArrayOutputStream()
        val chunk = ByteArray(8192)
        while (true) {
            val count = input.read(chunk)
            if (count == -1) break
            require(metadata.size() <= MAX_METADATA_BYTES - count) {
                "SigMF metadata exceeds the size limit"
            }
            metadata.write(chunk, 0, count)
        }
        val bytes = metadata.toByteArray()
        val reader = JsonReader(StringReader(bytes.decodeToString(throwOnInvalidSequence = true)))
        reader.strictness = Strictness.STRICT
        val root = JsonParser.parseReader(reader).asJsonObject
        require(reader.peek() == JsonToken.END_DOCUMENT) { "Unexpected data after SigMF metadata" }
        val global = root.getAsJsonObject("global")
        require(global.string("core:version")?.startsWith("1.") == true) { "Unsupported SigMF version" }
        global.getAsJsonArray("core:extensions")?.forEach {
            val extension = it.asJsonObject
            require(extension.string("name") == "zare" || extension.get("optional")?.asBoolean == true) {
                "Unsupported required SigMF extension"
            }
        }
        val format = datatypes.entries.firstOrNull { it.value == global.string("core:datatype") }?.key
            ?: error("Unsupported SigMF datatype")
        val rate = Math.toIntExact(global.integer("core:sample_rate") ?: error("Missing SigMF sample rate"))
        require(datasetBytes > 0 && datasetBytes % format.bytesPerComplex == 0L) {
            "SigMF dataset must contain complete complex samples"
        }
        val captures = root.getAsJsonArray("captures")
        require(captures.size() in 1..MAX_SEGMENTS)
        val segments = captures.map {
            val capture = it.asJsonObject
            val start = capture.integer("core:sample_start") ?: error("Missing SigMF sample start")
            require((capture.integer("core:header_bytes") ?: 0L) == 0L) {
                "SigMF dataset headers are unsupported"
            }
            Segment(
                start,
                capture.integer("core:global_index") ?: start,
                capture.integer("core:frequency") ?: error("Missing SigMF capture frequency"),
                capture.string("zare:gap_reason"),
                capture.string("core:datetime")?.let(Instant::parse),
                capture.integer("zare:usable_bandwidth")?.let(Math::toIntExact),
                capture.string("zare:adc_resolution"),
            )
        }
        require(global.string("core:dataset") == null &&
            (global.integer("core:offset") ?: 0L) == 0L &&
            (global.integer("core:trailing_bytes") ?: 0L) == 0L &&
            (global.integer("core:num_channels") ?: 1L) == 1L
        ) { "Only a conforming single-channel SigMF dataset is supported" }
        val saved = global.getAsJsonObject("zare:receiver")
        val receiver = saved?.let {
            ReceiverSettings(
                mode = DemodMode.valueOf(checkNotNull(it.string("mode"))),
                nfmBandwidthHz = it.int("nfmBandwidthHz"),
                amBandwidthHz = it.int("amBandwidthHz"),
                ssbBandwidthHz = it.int("ssbBandwidthHz"),
                squelchEnabled = it.bool("squelchEnabled"),
                squelchDbfs = it.int("squelchDbfs"),
                amAgc = it.bool("amAgc"),
            )
        }
        return Recording(
            format, rate, datasetBytes / format.bytesPerComplex, segments,
            global.string("core:hw"), global.string("core:recorder"),
            receiver, saved?.int("offsetHz") ?: 0,
            global.string("zare:source_id"), global.string("zare:segment_id"),
            m17EncryptedStreamObserved = global.has("zare:m17_encrypted_stream_observed") && global.bool("zare:m17_encrypted_stream_observed"),
            paintHint = PaintHint.parse(global.string("zare:spectrogram"))?.takeIf {
                it.target != PaintTarget.WAV && it.first + it.length <= datasetBytes / format.bytesPerComplex
            },
        )
    }

    /**
     * Emit borrowed source blocks with their actual center and original index.
     * The callback can stop replay by returning false. Gaps are never filled.
     */
    fun readBlocks(
        input: InputStream,
        recording: Recording,
        emit: (centerHz: Long, block: BorrowedIqBlock) -> Boolean,
    ) {
        val source = DataInputStream(input)
        val width = recording.format.bytesPerComplex
        val buffer = ByteArray(REPLAY_BLOCK_COMPLEX * width)
        var nextGlobal: Long? = null
        var previousCenter: Long? = null
        recording.segments.forEachIndexed { i, segment ->
            val end = recording.segments.getOrNull(i + 1)?.sampleStart ?: recording.samples
            val reason = segment.gapReason ?: when {
                nextGlobal != null && nextGlobal != segment.globalIndex -> "Source sample gap"
                previousCenter != null && previousCenter != segment.centerHz -> "Hardware retune"
                else -> null
            }
            var stored = segment.sampleStart
            var global = segment.globalIndex
            while (stored < end) {
                val count = minOf(end - stored, REPLAY_BLOCK_COMPLEX.toLong()).toInt()
                val bytes = count * width
                source.readFully(buffer, 0, bytes)
                val block = BorrowedIqBlock(
                    buffer, bytes, recording.format, global,
                    reason.takeIf { stored == segment.sampleStart },
                )
                if (!emit(segment.centerHz, block)) return
                global += count
                stored += count
            }
            nextGlobal = global
            previousCenter = segment.centerHz
        }
        require(source.read() == -1) { "Unexpected trailing SigMF IQ data" }
    }

    private fun JsonObject.int(name: String) = Math.toIntExact(checkNotNull(integer(name)))

    private fun JsonObject.bool(name: String): Boolean {
        val value = getAsJsonPrimitive(name)
        require(value.isBoolean) { "Expected a SigMF boolean for $name" }
        return value.asBoolean
    }

    private fun JsonObject.integer(name: String): Long? = get(name)?.let {
        val value = it.asJsonPrimitive
        require(value.isNumber) { "Expected a SigMF number for $name" }
        value.asBigDecimal.longValueExact()
    }

    private fun JsonObject.string(name: String): String? = get(name)?.let {
        val value = it.asJsonPrimitive
        require(value.isString) { "Expected a SigMF string for $name" }
        value.asString
    }
}
