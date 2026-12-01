package dev.carpathian.sdr.core

import dev.carpathian.sdr.core.textpaint.PaintHint
import dev.carpathian.sdr.core.textpaint.PaintTarget
import java.io.File
import java.io.RandomAccessFile

enum class WavEncoding {
    PCM,
    IEEE_FLOAT,
}

data class WavInfo(
    val sampleRate: Int,
    val channels: Int,
    val dataOffset: Long,
    val dataBytes: Long,
    val bitsPerSample: Int = 16,
    val encoding: WavEncoding = WavEncoding.PCM,
    val paintHint: PaintHint? = null,
    val receivedText: ReceivedTextWav? = null,
) {
    val blockAlign
        get() = channels * (bitsPerSample / 8)

    val frames
        get() = dataBytes / blockAlign

    val durationMs
        get() = frames * 1000 / sampleRate

    fun frameAtMillis(ms: Long): Long =
        when {
            ms <= 0 -> 0
            ms >= durationMs -> frames
            else -> ms * sampleRate / 1000
        }
}

/**
 * Bounded RIFF parser. Integer/float mono/stereo; unknown chunks and their odd-byte padding are
 * skipped. Never allocate based on an untrusted chunk length.
 */
object WavFile {
    const val MAX_BYTES = 512L * 1024 * 1024
    const val MAX_DURATION_SECONDS = 30 * 60

    internal fun maxFramesAt(sampleRate: Int) = sampleRate.toLong() * MAX_DURATION_SECONDS

    fun inspect(file: File): WavInfo =
        RandomAccessFile(file, "r").use(::inspect)

    internal fun inspect(input: RandomAccessFile): WavInfo =
        with(input) {
            fun u16(): Int = input.readUnsignedByte() or (input.readUnsignedByte() shl 8)
            fun u32(): Long = u16().toLong() or (u16().toLong() shl 16)
            fun tag(): String =
                ByteArray(4).also { input.readFully(it) }.toString(Charsets.US_ASCII)
            val length = input.length()
            require(length in 44..MAX_BYTES) { "WAV must be 44 bytes–512 MiB" }
            require(tag() == "RIFF") { "Expected little-endian RIFF WAV" }
            require(u32() + 8 == length && tag() == "WAVE") { "Invalid WAV container length/type" }
            var rate = 0
            var channels = 0
            var bits = 0
            var encoding = WavEncoding.PCM
            var offset = -1L
            var bytes = 0L
            var hint: PaintHint? = null
            var received: ReceivedTextWav? = null
            var chunks = 0
            while (input.filePointer < length) {
                require(++chunks <= 4096 && length - input.filePointer >= 8) {
                    "Invalid/excessive WAV chunks"
                }
                val kind = tag()
                val size = u32()
                val start = input.filePointer
                val next = start + size + (size and 1L)
                require(next <= length) { "Truncated WAV chunk" }
                when (kind) {
                    "fmt " -> {
                        require(rate == 0 && size >= 16) { "Duplicate/invalid WAV format" }
                        var format = u16()
                        channels = u16()
                        val hz = u32()
                        val byteRate = u32()
                        val align = u16()
                        bits = u16()
                        require(channels in 1..2 && hz in 8000..96000) {
                            "Use mono/stereo WAV at 8–96 kHz"
                        }
                        if (format == 0xfffe) {
                            require(size >= 40) { "Truncated extensible WAV format" }
                            val extension = u16()
                            require(extension >= 22 && extension.toLong() <= size - 18) {
                                "Invalid extensible WAV format size"
                            }
                            val validBits = u16()
                            u32() // Speaker mask; mono/stereo input is averaged independently of
                            // routing.
                            val subformat = u32()
                            val guidTail = ByteArray(12).also { input.readFully(it) }
                            require(
                                guidTail.contentEquals(
                                    byteArrayOf(
                                        0,
                                        0,
                                        16,
                                        0,
                                        128.toByte(),
                                        0,
                                        0,
                                        170.toByte(),
                                        0,
                                        56,
                                        155.toByte(),
                                        113,
                                    )
                                )
                            ) {
                                "Unsupported extensible WAV subformat"
                            }
                            require(subformat == 1L || subformat == 3L) {
                                "Unsupported extensible WAV encoding $subformat"
                            }
                            format = subformat.toInt()
                            require(validBits == 0 || validBits in 1..bits) {
                                "Invalid WAV valid-bit count"
                            }
                            require(format != 3 || validBits == 0 || validBits == bits) {
                                "Invalid floating-point WAV valid-bit count"
                            }
                        }
                        encoding =
                            when (format) {
                                1 -> WavEncoding.PCM
                                3 -> WavEncoding.IEEE_FLOAT
                                else ->
                                    error(
                                        "Unsupported WAV encoding 0x${format.toString(16).padStart(4, '0')}; use PCM or IEEE float WAV"
                                    )
                            }
                        require(
                            if (encoding == WavEncoding.PCM) bits in listOf(8, 16, 24, 32)
                            else bits == 32 || bits == 64
                        ) {
                            "Use PCM 8/16/24/32-bit or IEEE float 32/64-bit WAV"
                        }
                        require(align == channels * (bits / 8) && byteRate == hz * align) {
                            "Invalid WAV alignment/byte rate"
                        }
                        rate = hz.toInt()
                    }
                    "zSRX" ->
                        if (size in 1..80) {
                            val data = ByteArray(size.toInt())
                            input.readFully(data)
                            received = ReceivedTextWav.parse(data.toString(Charsets.US_ASCII))
                        }
                    "zSPG" ->
                        if (size in 1..80) {
                            hint =
                                PaintHint.parse(
                                    ByteArray(size.toInt())
                                        .also(input::readFully)
                                        .toString(Charsets.US_ASCII)
                                )
                        }
                    "data" -> {
                        require(offset < 0) { "Multiple WAV data chunks are unsupported" }
                        offset = start
                        bytes = size
                    }
                }
                input.seek(next)
            }
            require(rate > 0 && offset >= 0 && bytes > 0 && bytes % (channels * (bits / 8)) == 0L) {
                "WAV needs complete PCM frames"
            }
            WavInfo(
                    rate,
                    channels,
                    offset,
                    bytes,
                    bits,
                    encoding,
                    hint?.takeIf {
                        it.target == PaintTarget.WAV &&
                            it.first + it.length <= bytes / (channels * (bits / 8))
                    },
                    received?.takeIf { hint == null && it.onset < bytes / (channels * (bits / 8)) },
                )
                .also { require(it.frames <= maxFramesAt(rate)) { "WAV exceeds 30-minute limit" } }
        }
}

/**
 * Borrowed mono floats at the FILE's fixed clock. Stereo is averaged; no playback volume or
 * resampling is applied. A future decoder host must negotiate this rate.
 */
class WavPcmReader(file: File) : AutoCloseable {
    private val bytes = ByteArray(2048 * 2 * 8)
    private val input = RandomAccessFile(file, "r")
    val info: WavInfo
    var positionFrames = 0L
        private set

    init {
        try {
            info = WavFile.inspect(input)
            input.seek(info.dataOffset)
        } catch (error: Throwable) {
            input.close()
            throw error
        }
    }

    fun seekFrame(frame: Long) {
        positionFrames = frame.coerceIn(0, info.frames)
        input.seek(info.dataOffset + positionFrames * info.blockAlign)
    }

    fun read(pcm: FloatArray, maxFrames: Int = pcm.size): Int {
        require(maxFrames in 0..2048 && maxFrames <= pcm.size)
        val n = minOf(maxFrames.toLong(), info.frames - positionFrames).toInt()
        input.readFully(bytes, 0, n * info.blockAlign)
        val sampleBytes = info.bitsPerSample / 8
        fun sample(at: Int): Float {
            fun u8(i: Int) = bytes[at + i].toInt() and 255
            fun i32() = u8(0) or (u8(1) shl 8) or (u8(2) shl 16) or (bytes[at + 3].toInt() shl 24)
            if (info.encoding == WavEncoding.IEEE_FLOAT) {
                val value =
                    if (info.bitsPerSample == 32) Float.fromBits(i32()).toDouble()
                    else {
                        var raw = 0L
                        repeat(8) { raw = raw or (u8(it).toLong() shl (it * 8)) }
                        Double.fromBits(raw)
                    }
                return if (value.isFinite()) value.coerceIn(-1.0, 1.0).toFloat() else 0f
            }
            return when (info.bitsPerSample) {
                8 -> (u8(0) - 128) / 128f
                16 -> ((u8(0) or (bytes[at + 1].toInt() shl 8)).toShort().toInt()) / 32768f
                24 -> (u8(0) or (u8(1) shl 8) or (bytes[at + 2].toInt() shl 16)) / 8388608f
                else -> i32() / 2147483648f
            }
        }
        repeat(n) { i ->
            val at = i * info.blockAlign
            pcm[i] =
                if (info.channels == 1) sample(at)
                else (sample(at) + sample(at + sampleBytes)) * .5f
        }
        positionFrames += n
        return n
    }

    override fun close() {
        input.close()
    }
}
