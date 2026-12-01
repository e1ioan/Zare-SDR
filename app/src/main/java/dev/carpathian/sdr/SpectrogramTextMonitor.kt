package dev.carpathian.sdr

import android.os.Debug
import dev.carpathian.sdr.core.ReceivedTextWav
import dev.carpathian.sdr.core.signalid.SignalTimeRange
import dev.carpathian.sdr.core.spectrogram.NfmTextDetector
import dev.carpathian.sdr.core.spectrogram.audioSpectrum
import java.io.*
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** One private 8 kHz PCM capture. The writer, pending alert and open viewer own references. */
internal class DetectedTextClip(val file: File, val hz: Long, val onset: Long) {
    val frames = MutableStateFlow(0L)
    val finished = MutableStateFlow(false)
    val saveStatus = MutableStateFlow<String?>(null)
    private val references = AtomicInteger(1)

    fun retain() = apply { references.incrementAndGet() }

    fun release() {
        if (references.decrementAndGet() == 0) cleanup.execute { file.delete() }
    }

    companion object {
        private val cleanup =
            Executors.newSingleThreadExecutor { work ->
                Thread(work, "SpectroText-cleanup").apply { isDaemon = true }
            }
        val processPrefix = "text-" + UUID.randomUUID() + "-"
    }

    fun spectrum(range: SignalTimeRange) =
        RandomAccessFile(file, "r").use { input ->
            val first = ceil(range.startMs * 8).toLong().coerceAtLeast(0)
            val end = min(frames.value, ceil(range.endMs * 8).toLong())
            if (end <= first || end - first > 20001) return@use null
            input.seek(first * 2)
            val bytes = ByteArray(((end - first) * 2).toInt())
            input.readFully(bytes)
            val pcm =
                DoubleArray(bytes.size / 2) { i ->
                    ((bytes[2 * i].toInt() and 255) or (bytes[2 * i + 1].toInt() shl 8)) / 32768.0
                }
            audioSpectrum(pcm, 8000, first / 8.0)
        }
}

internal data class TextMonitorState(
    val hz: Long? = null,
    val pending: List<DetectedTextClip> = emptyList(),
    val viewer: DetectedTextClip? = null,
    val error: String? = null,
) {
    val alert
        get() = pending.firstOrNull()
}

/** The audio owner only copies a borrowed PCM block into a bounded mailbox. */
internal class SpectrogramTextMonitor(private val canAutoRecord: () -> Boolean = { true }) {
    private val mutable = MutableStateFlow(TextMonitorState())
    val ui = mutable.asStateFlow()
    val wavs = SpectrogramWavSaver { message ->
        synchronized(this) { mutable.value = mutable.value.copy(error = message) }
    }
    @Volatile private var run: Run? = null
    @Volatile
    var diagnostics = "off"
        private set

    @Synchronized
    fun arm(session: Long, hz: Long, cache: File, source: String = "UNKNOWN") {
        run?.let { endSession(it.session) }
        val next = Run(session, hz, File(cache, "spectrogram-monitor"), source)
        run = next
        diagnostics = "starting"
        mutable.value = mutable.value.copy(hz = hz, error = null)
        next.start()
    }

    @Synchronized
    fun endSession(session: Long, drain: Boolean = false) {
        val r = run ?: return
        if (r.session != session) return
        if (!r.ending) {
            r.ending = true
            // The reserved slot wakes an idle worker and follows already accepted audio at EOF.
            check(r.ready.offer(r.stopBlock))
        }
        if (!drain) {
            r.generation++
            run = null
        }
        mutable.value = mutable.value.copy(hz = null)
    }

    @Synchronized
    fun offer(
        session: Long,
        hz: Long,
        epoch: Long,
        revision: Long,
        first: Long,
        gap: Boolean,
        pcm: FloatArray,
        count: Int,
    ) {
        val r = run ?: return
        if (session != r.session || r.ending) return
        if (hz != r.hz) {
            endSession(session)
            return
        }
        if (gap || r.next != first || r.epoch != epoch || r.revision != revision) r.generation++
        r.epoch = epoch
        r.revision = revision
        r.next = first + count
        val b = r.free.poll()
        if (b == null || count > 1024) {
            if (b != null) r.free.offer(b)
            r.generation++
            r.drops++
            return
        }
        pcm.copyInto(b.pcm, 0, 0, count)
        b.n = count
        b.generation = r.generation
        check(r.ready.offer(b))
    }

    @Synchronized
    fun open(clip: DetectedTextClip) {
        val st = mutable.value
        if (clip !in st.pending) return
        st.viewer?.release()
        mutable.value = st.copy(pending = st.pending - clip, viewer = clip)
    }

    @Synchronized
    fun openNamed(id: String) {
        val st = mutable.value
        if (st.viewer?.file?.name == id) return
        val clip = st.pending.firstOrNull { it.file.name == id }
        if (clip != null) open(clip)
        else mutable.value = st.copy(error = "This temporary capture has expired.")
    }

    @Synchronized
    fun closeViewer() {
        mutable.value.viewer?.release()
        mutable.value = mutable.value.copy(viewer = null)
    }

    @Synchronized
    fun dismissAlert(clip: DetectedTextClip) {
        if (clip !in mutable.value.pending) return
        mutable.value = mutable.value.copy(pending = mutable.value.pending - clip)
        clip.release()
    }

    @Synchronized
    fun clearError() {
        mutable.value = mutable.value.copy(error = null)
    }

    private class Block {
        val pcm = FloatArray(1024)
        var n = 0
        var generation = 0L
    }

    private inner class Run(val session: Long, val hz: Long, val dir: File, val source: String) :
        Thread("SpectroText-NFM"), NfmTextDetector.Output {
        val free = ArrayBlockingQueue<Block>(32).apply { repeat(32) { add(Block()) } }
        val stopBlock = Block()
        val ready = ArrayBlockingQueue<Block>(free.size + 1)
        @Volatile var ending = false
        @Volatile var generation = 0L
        @Volatile var drops = 0L
        var next = -1L
        var epoch = -1L
        var revision = -1L
        private var reading = -1L
        private val detector = NfmTextDetector(this)
        private val history = ShortArray(3 * 8000)
        private var seen = 0L
        private var clip: DetectedTextClip? = null
        private var writer: BufferedOutputStream? = null
        private var saveOnEnd: ReceivedTextWav? = null
        private var written = 0L
        private var fed = 0L
        private var cpuStart = 0L
        private var hits = 0
        private var lastEvidenceMs = -1L

        init {
            isDaemon = true
        }

        override fun run() {
            cpuStart = Debug.threadCpuTimeNanos()
            try {
                if (!dir.isDirectory && !dir.mkdirs() && !dir.isDirectory)
                    throw IOException("Cannot open the temporary spectrogram directory.")
                dir.listFiles { f ->
                        f.name.startsWith("text-") &&
                            f.name.endsWith(".pcm") &&
                            !f.name.startsWith(DetectedTextClip.processPrefix)
                    }
                    ?.forEach { it.delete() }
                while (true) {
                    if (run !== this) break
                    val b = ready.take()
                    if (b === stopBlock) break
                    try {
                        if (b.generation != generation) continue
                        if (reading != b.generation) {
                            detector.reset()
                            seen = 0
                            reading = b.generation
                        }
                        detector.push64k(b.pcm, b.n)
                        fed += b.n
                        if (fed / 64000 != (fed - b.n) / 64000) report()
                    } finally {
                        free.offer(b)
                    }
                }
            } catch (e: Exception) {
                if (saveOnEnd != null) clip?.saveStatus?.value = "WAV could not be completed"
                saveOnEnd = null
                synchronized(this@SpectrogramTextMonitor) {
                    if (run === this)
                        mutable.value =
                            mutable.value.copy(error = e.message ?: "Spectrogram monitor failed.")
                }
            } finally {
                try {
                    end()
                } catch (_: IOException) {}
                synchronized(this@SpectrogramTextMonitor) {
                    if (run === this) {
                        report()
                        run = null
                        mutable.value = mutable.value.copy(hz = null)
                    }
                }
            }
        }

        private fun report() {
            if (run === this)
                diagnostics =
                    "audioFrames=$fed threadCpuMs=${(Debug.threadCpuTimeNanos()-cpuStart)/1_000_000} queueDrops=$drops alerts=$hits evidenceToTriggerMs=$lastEvidenceMs"
        }

        override fun sample(value: Float) {
            val pcm = (value.coerceIn(-1f, 1f) * 32767).roundToInt().toShort()
            history[(seen % history.size).toInt()] = pcm
            seen++
            if (writer != null) {
                append(pcm)
                if (written % 2048 == 0L) {
                    publishLength()
                    if (written % 65536 == 0L) checkSpace()
                }
            }
        }

        private fun checkSpace() {
            if (dir.usableSpace < 8L * 1024 * 1024)
                throw IOException("Spectrogram monitoring stopped because device storage is low.")
        }

        private fun append(value: Short) {
            val out = writer ?: return
            out.write(value.toInt() and 255)
            out.write(value.toInt() shr 8 and 255)
            written++
        }

        private fun publishLength() {
            writer?.flush()
            clip?.frames?.value = written
        }

        override fun start(onset: Long, detected: Long) {
            if (reading != generation || run !== this) return
            val first = max(0L, seen - history.size)
            checkSpace()
            val c =
                DetectedTextClip(
                    File.createTempFile(DetectedTextClip.processPrefix, ".pcm", dir),
                    hz,
                    (onset - first).coerceAtLeast(0),
                )
            clip = c
            written = 0
            writer = c.file.outputStream().buffered()
            for (i in first until seen) append(history[(i % history.size).toInt()])
            publishLength()
            synchronized(this@SpectrogramTextMonitor) {
                if (run === this && reading == generation) {
                    val pending = mutable.value.pending + c.retain()
                    mutable.value = mutable.value.copy(pending = pending.takeLast(8))
                    if (pending.size > 8) pending.first().release()
                    if (wavs.enabled.value && canAutoRecord()) {
                        saveOnEnd =
                            ReceivedTextWav(
                                c.onset,
                                hz,
                                System.currentTimeMillis() - written / 8,
                                source,
                            )
                        c.saveStatus.value = "Auto-recording WAV"
                    }
                    hits++
                    lastEvidenceMs = (detected - onset) / 8
                }
            }
        }

        override fun end() {
            val c = clip ?: return
            try {
                writer?.close()
                c.frames.value = written
                saveOnEnd?.let { metadata ->
                    c.saveStatus.value = "Saving WAV…"
                    wavs.save(c, metadata)
                }
            } catch (e: IOException) {
                c.saveStatus.value = if (saveOnEnd != null) "WAV could not be completed" else null
                throw e
            } finally {
                saveOnEnd = null
                c.finished.value = true
                c.release()
                writer = null
                clip = null
            }
        }
    }
}
