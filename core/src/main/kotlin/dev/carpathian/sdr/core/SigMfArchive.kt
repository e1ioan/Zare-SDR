package dev.carpathian.sdr.core

import dev.carpathian.sdr.core.textpaint.PaintHint
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile

/** The single-recording, uncompressed tar profile used by Zare's portable .sigmf files. */
object SigMfArchive {
    private const val BLOCK = 512
    private const val MAX_META = 1_048_576L
    const val MAX_OVERHEAD_BYTES = MAX_META + 6 * BLOCK
    // Bounds streams before their metadata is available, including imported CF32 recordings.
    val MAX_BYTES = ReferenceIq.MAX_DURATION_SECONDS.toLong() * ProcessingRates.MAX_INPUT *
        SampleFormat.entries.maxOf { it.bytesPerComplex } + MAX_OVERHEAD_BYTES
    private const val DATA = "recording.sigmf-data"
    private const val META = "recording.sigmf-meta"

    @ConsistentCopyVisibility
    data class Contents internal constructor(val recording: SigMf.Recording, internal val dataStart: Long)

    fun write(
        output: OutputStream,
        samples: Long,
        format: SampleFormat,
        sampleRate: Int,
        hardware: String,
        recorder: String,
        receiver: ReceiverSettings? = null,
        offsetHz: Int = 0,
        capabilities: Capabilities? = null,
        paintHint: PaintHint? = null,
        writeData: (SigMf.Writer) -> Unit,
    ) {
        val size = Math.multiplyExact(samples, format.bytesPerComplex.toLong())
        require(size in 1..(MAX_BYTES - MAX_OVERHEAD_BYTES)) { "SigMF dataset exceeds the size limit" }
        writeHeader(output, DATA, size)
        val limited = object : OutputStream() {
            var remaining = size
            override fun write(b: Int) {
                check(remaining > 0) { "Too many samples for SigMF archive" }
                output.write(b)
                remaining--
            }
            override fun write(b: ByteArray, off: Int, len: Int) {
                check(len <= remaining) { "Too many samples for SigMF archive" }
                output.write(b, off, len)
                remaining -= len
            }
        }
        val writer = SigMf.Writer(limited, format, sampleRate, hardware, recorder, receiver, offsetHz, capabilities = capabilities)
        writeData(writer)
        check(limited.remaining == 0L) { "Incomplete SigMF dataset" }
        pad(output, size)
        val metadata = ByteArrayOutputStream()
        SigMf.writeMetadata(metadata, writer.recording().copy(paintHint = paintHint))
        writeHeader(output, META, metadata.size().toLong())
        metadata.writeTo(output)
        pad(output, metadata.size().toLong())
        output.write(ByteArray(2 * BLOCK))
    }

    /**
     * Synchronous disk-owner writer for recordings whose final length is unknown.
     * The caller owns the partial file, sync, inspection and atomic publication.
     */
    class StreamingWriter(
        private val file: RandomAccessFile,
        private val format: SampleFormat,
        sampleRate: Int,
        hardware: String?,
        recorder: String?,
        receiver: ReceiverSettings,
        offsetHz: Int,
        sourceId: String,
        segmentId: String,
    ) {
        private val output = object : OutputStream() {
            override fun write(b: Int) = file.write(b)
            override fun write(b: ByteArray, off: Int, len: Int) = file.write(b, off, len)
        }
        private val writer = SigMf.Writer(
            output, format, sampleRate, hardware, recorder, receiver, offsetHz, sourceId, segmentId,
        )
        private var finished = false

        init {
            file.setLength(0)
            writeHeader(output, DATA, 0)
        }

        fun write(block: BorrowedIqBlock, centerHz: Long, time: java.time.Instant? = null) {
            check(!finished)
            check(block.byteCount <= MAX_BYTES - MAX_OVERHEAD_BYTES - (file.filePointer - BLOCK))
            writer.write(block, centerHz, time)
        }

        fun finish() {
            check(!finished)
            val recording = writer.recording()
            val size = Math.multiplyExact(recording.samples, format.bytesPerComplex.toLong())
            check(file.filePointer == BLOCK + size)
            pad(output, size)
            val metadata = ByteArrayOutputStream()
            SigMf.writeMetadata(metadata, recording)
            writeHeader(output, META, metadata.size().toLong())
            metadata.writeTo(output)
            pad(output, metadata.size().toLong())
            output.write(ByteArray(2 * BLOCK))
            val end = file.filePointer
            file.seek(0)
            writeHeader(output, DATA, size)
            file.seek(end)
            finished = true
        }
    }

    fun inspect(file: File): Contents = RandomAccessFile(file, "r").use(::inspect)

    /** Validate and replay from the same open file handle. */
    fun readBlocks(
        file: File,
        expected: Contents,
        emit: (centerHz: Long, block: BorrowedIqBlock) -> Boolean,
    ) {
        RandomAccessFile(file, "r").use { input ->
            val contents = inspect(input)
            require(contents == expected) { "SigMF recording changed before replay" }
            val recording = contents.recording
            input.seek(contents.dataStart)
            SigMf.readBlocks(
                bounded(input, recording.samples * recording.format.bytesPerComplex),
                recording,
                emit,
            )
        }
    }

    private data class Member(val name: String, val start: Long, val size: Long)

    private fun inspect(input: RandomAccessFile): Contents {
        require(input.length() in (4L * BLOCK)..MAX_BYTES) { "Invalid SigMF archive size" }
        val members = mutableListOf<Member>()
        var paxPath: String? = null
        var paxSize: Long? = null
        var headers = 0
        while (true) {
            val header = ByteArray(BLOCK).also(input::readFully)
            if (header.all { it == 0.toByte() }) {
                input.seek(input.filePointer - BLOCK)
                break
            }
            require(++headers <= 16) { "Too many entries in SigMF archive" }
            require(header.field(257, 6) == "ustar") { "Expected an uncompressed SigMF tar recording" }
            val checksum = header.octal(148, 8)
            header.fill(' '.code.toByte(), 148, 156)
            require(header.sumOf { it.toInt() and 255 }.toLong() == checksum) { "Invalid SigMF archive header checksum" }
            val type = header[156].toInt().toChar()
            val storedSize = header.octal(124, 12)
            val start = input.filePointer
            if (type == 'x') {
                require(storedSize in 1..16_384L && storedSize <= input.length() - start)
                val fields = readPax(ByteArray(storedSize.toInt()).also(input::readFully))
                paxPath = fields["path"]
                paxSize = fields["size"]?.toLong()
                input.seek(start + storedSize + padding(storedSize))
                continue
            }
            val prefix = header.field(345, 155)
            val name = paxPath ?: listOf(prefix, header.field(0, 100))
                .filter { it.isNotEmpty() }.joinToString("/")
            val size = paxSize ?: storedSize
            paxPath = null
            paxSize = null
            require(name.trimEnd('/').split('/').none { it.isEmpty() || it == "." || it == ".." } &&
                '\\' !in name && name.none { it.isISOControl() }) { "Invalid SigMF archive member name" }
            require(size in 0..(input.length() - start)) { "Invalid SigMF archive member size" }
            when (type) {
                '5' -> require(size == 0L) { "Invalid SigMF archive directory" }
                '0', '\u0000' -> {
                    require(size > 0L && members.size < 2) { "Expected one SigMF data and metadata pair" }
                    members += Member(name, start, size)
                }
                else -> error("Unsupported SigMF archive member")
            }
            input.seek(start + size + padding(size))
        }
        // Standard tar writers may add all-zero padding to the final record.
        val trailing = input.length() - input.filePointer
        require(trailing in (2L * BLOCK)..(128L * BLOCK) && trailing % BLOCK == 0L)
        val trailer = ByteArray(BLOCK)
        repeat((trailing / BLOCK).toInt()) {
            input.readFully(trailer)
            require(trailer.all { it == 0.toByte() }) { "Unexpected entries in SigMF archive" }
        }
        val data = members.single { it.name.endsWith(".sigmf-data") }
        val meta = members.single { it.name.endsWith(".sigmf-meta") }
        require(data.name.removeSuffix(".sigmf-data") == meta.name.removeSuffix(".sigmf-meta"))
        require(meta.size <= MAX_META) { "SigMF metadata exceeds the size limit" }
        input.seek(meta.start)
        return Contents(SigMf.readMetadata(bounded(input, meta.size), data.size), data.start)
    }

    private fun readPax(bytes: ByteArray): Map<String, String> {
        val fields = mutableMapOf<String, String>()
        var start = 0
        while (start < bytes.size) {
            var split = start
            while (split < bytes.size && bytes[split].toInt() in '0'.code..'9'.code) split++
            require(split > start && split < bytes.size && bytes[split] == ' '.code.toByte())
            val size = String(bytes, start, split - start, Charsets.US_ASCII).toInt()
            require(size in (split - start + 4)..(bytes.size - start))
            val end = start + size
            require(bytes[end - 1] == '\n'.code.toByte())
            val assignment = bytes.decodeToString(split + 1, end - 1, throwOnInvalidSequence = true)
            val equals = assignment.indexOf('=')
            require(equals > 0)
            val key = assignment.substring(0, equals)
            require(!key.contains("sparse", ignoreCase = true) && key != "linkpath")
            fields[key] = assignment.substring(equals + 1)
            start = end
        }
        return fields
    }

    private fun bounded(input: RandomAccessFile, size: Long) = object : InputStream() {
        private var remaining = size
        override fun read(): Int {
            if (remaining == 0L) return -1
            return input.read().also { if (it >= 0) remaining-- }
        }
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            if (remaining == 0L) return -1
            return input.read(b, off, minOf(remaining, len.toLong()).toInt())
                .also { if (it > 0) remaining -= it }
        }
    }

    private fun writeHeader(output: OutputStream, name: String, size: Long) {
        val header = ByteArray(BLOCK)
        fun put(value: String, start: Int) = value.toByteArray(Charsets.US_ASCII).copyInto(header, start)
        put(name, 0)
        put("0000644", 100)
        put("0000000", 108)
        put("0000000", 116)
        put(size.toString(8).padStart(11, '0'), 124)
        put("00000000000", 136)
        header.fill(' '.code.toByte(), 148, 156)
        put("0", 156)
        put("ustar", 257)
        put("00", 263)
        put(header.sumOf { it.toInt() and 255 }.toString(8).padStart(6, '0') + "\u0000 ", 148)
        output.write(header)
    }

    private fun ByteArray.field(start: Int, size: Int) =
        String(this, start, size, Charsets.US_ASCII).substringBefore('\u0000')

    private fun ByteArray.octal(start: Int, size: Int): Long =
        field(start, size).trim().toLong(8)

    private fun padding(size: Long) = ((BLOCK - size % BLOCK) % BLOCK).toInt()
    private fun pad(output: OutputStream, size: Long) = output.write(ByteArray(padding(size)))
}
