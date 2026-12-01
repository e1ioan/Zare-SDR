package dev.carpathian.sdr.core

import dev.carpathian.sdr.core.textpaint.PaintHint
import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.math.roundToInt

/** Mono PCM16 at the explicit source rate (64 kHz by default), before playback controls. */
class PcmWavWriter(file: File, private val sampleRate: Int = SAMPLE_RATE) : AutoCloseable {
    init {
        require(sampleRate in 8000..96000)
    }

    private val frameLimit = WavFile.maxFramesAt(sampleRate)
    private val bytes = ByteArray(4096)
    private val output = RandomAccessFile(file, "rw")
    var frames = 0L
        private set

    init {
        try {
            output.setLength(0)
            output.write(ByteArray(44))
        } catch (error: Throwable) {
            output.close()
            throw error
        }
    }

    fun write(pcm: FloatArray, count: Int) {
        require(count in 0..2048 && count <= pcm.size)
        require(frames + count <= frameLimit)
        repeat(count) { i ->
            val v = pcm[i]
            val sample =
                if (!v.isFinite()) 0
                else (v.coerceIn(-1f, 1f) * 32768f).roundToInt().coerceIn(-32768, 32767)
            bytes[2 * i] = sample.toByte()
            bytes[2 * i + 1] = (sample shr 8).toByte()
        }
        output.write(bytes, 0, count * 2)
        frames += count
    }

    /** Copy already quantized mono samples without a float round trip. */
    fun writePcm16Le(pcm: ByteArray, byteCount: Int) {
        require(byteCount in 0..pcm.size && byteCount % 2 == 0)
        require(frames + byteCount / 2 <= frameLimit)
        output.write(pcm, 0, byteCount)
        frames += byteCount / 2
    }

    fun finish(paintHint: PaintHint? = null, receivedText: ReceivedTextWav? = null) {
        require(paintHint == null || receivedText == null)
        require(receivedText == null || receivedText.onset in 0 until frames)
        fun le16(v: Int) {
            output.write(v)
            output.write(v ushr 8)
        }
        fun le32(v: Long) {
            repeat(4) { output.write((v ushr (8 * it)).toInt()) }
        }
        val marker = paintHint?.encode() ?: receivedText?.encode()
        if (marker != null) {
            val bytes = marker.toByteArray(Charsets.US_ASCII)
            output.seek(44 + frames * 2)
            output.writeBytes(if (receivedText == null) "zSPG" else "zSRX")
            le32(bytes.size.toLong())
            output.write(bytes)
            if (bytes.size % 2 != 0) output.write(0)
        }
        output.seek(0)
        output.writeBytes("RIFF")
        le32(output.length() - 8)
        output.writeBytes("WAVEfmt ")
        le32(16)
        le16(1)
        le16(1)
        le32(sampleRate.toLong())
        le32(sampleRate * 2L)
        le16(2)
        le16(16)
        output.writeBytes("data")
        le32(frames * 2)
        output.fd.sync()
    }

    override fun close() {
        output.close()
    }

    companion object {
        const val SAMPLE_RATE = 64000
        const val MAX_FRAMES = 1L * SAMPLE_RATE * WavFile.MAX_DURATION_SECONDS
    }
}

/** Bounded pooled ownership: no disk I/O or capacity waits on the DSP producer. */
internal class PcmQueue(capacity: Int = 32) {
    class Block(val pcm: FloatArray = FloatArray(2048), var count: Int = 0)

    private val free = ArrayBlockingQueue<Block>(capacity + 2)
    private val full = ArrayBlockingQueue<Block>(capacity)

    init {
        repeat(capacity + 2) { free.add(Block()) }
    }

    fun offer(pcm: FloatArray, count: Int): Boolean {
        require(count in 0..2048 && count <= pcm.size)
        val block = free.poll() ?: return false
        pcm.copyInto(block.pcm, endIndex = count)
        block.count = count
        if (full.offer(block)) return true
        check(free.offer(block))
        return false
    }

    fun take(): Block? = full.poll(50, TimeUnit.MILLISECONDS)

    fun release(block: Block) {
        check(free.offer(block))
    }

    val empty
        get() = full.isEmpty()
}

/**
 * Completes asynchronously. Stop drains accepted samples; overflow/error discards only this file.
 * Unique destination + atomic promotion prevents exposing a half-written WAV or replacing older
 * audio.
 */
class WavCapture(
    private val destination: File,
    private val maxFrames: Long = PcmWavWriter.MAX_FRAMES,
    private val progress: (Long) -> Unit = {},
    private val finished: (File?, String) -> Unit,
) {
    private val queue = PcmQueue()
    @Volatile private var ending: String? = null
    @Volatile private var failure: String? = null
    private var accepted = 0L

    init {
        require(maxFrames in 1..PcmWavWriter.MAX_FRAMES)
        thread(name = "zare-wav-writer") {
            val partial = File(destination.parentFile, "${destination.name}.partial")
            var result: File? = null
            var message: String
            try {
                var frames: Long
                PcmWavWriter(partial).use { output ->
                    var nextReport = PcmWavWriter.SAMPLE_RATE.toLong()
                    while (true) {
                        failure?.let { error(it) }
                        val block = queue.take()
                        if (block != null) {
                            try {
                                output.write(block.pcm, block.count)
                            } finally {
                                queue.release(block)
                            }
                            if (output.frames >= nextReport) {
                                progress(output.frames)
                                nextReport = output.frames + PcmWavWriter.SAMPLE_RATE
                            }
                        }
                        if (ending != null && queue.empty) break
                    }
                    failure?.let { error(it) }
                    require(output.frames > 0) { "No audio samples received" }
                    output.finish()
                    frames = output.frames
                }
                Files.move(partial.toPath(), destination.toPath(), StandardCopyOption.ATOMIC_MOVE)
                result = destination
                progress(frames)
                message =
                    "WAV saved · ${frames/PcmWavWriter.SAMPLE_RATE}s · ${ending ?: "finished"}"
            } catch (e: Exception) {
                message = "WAV discarded: ${e.message}"
            } finally {
                ending = ending ?: "Writer finished"
                partial.delete()
            }
            finished(result, message)
        }
    }

    @Synchronized
    fun offer(pcm: FloatArray, count: Int) {
        require(count in 0..2048 && count <= pcm.size)
        if (ending != null || failure != null) return
        val n = minOf(count.toLong(), maxFrames - accepted).toInt()
        if (n > 0 && !queue.offer(pcm, n)) {
            failure = "Writer could not keep up"
            ending = "overflow"
            return
        }
        accepted += n
        if (accepted >= maxFrames) ending = "Recording size limit reached"
    }

    @Synchronized
    fun finish(reason: String = "Recording stopped") {
        if (ending == null) ending = reason
    }
}
