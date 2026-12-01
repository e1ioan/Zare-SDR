package dev.carpathian.sdr

import android.content.Context
import android.content.SharedPreferences
import dev.carpathian.sdr.core.PcmWavWriter
import dev.carpathian.sdr.core.ReceivedTextWav
import java.io.DataInputStream
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** The detector only hands over a reference. File copying and fsync run on the archive worker. */
internal class SpectrogramWavSaver(private val error: (String) -> Unit) {
    private var preferences: SharedPreferences? = null
    @Volatile private var directory: File? = null
    private val mutable = MutableStateFlow(false)
    val enabled = mutable.asStateFlow()
    private val worker =
        ThreadPoolExecutor(
            0,
            1,
            30,
            TimeUnit.SECONDS,
            ArrayBlockingQueue(8),
            { task -> Thread(task, "SpectroText-WAV").apply { isDaemon = true } },
        )
    private var cleaned = false

    private companion object {
        val prefix = "spectro-" + UUID.randomUUID() + "-"
    }

    fun configure(context: Context) {
        val app = context.applicationContext
        directory = File(app.filesDir, "audio")
        preferences = app.getSharedPreferences("spectrogram-recording", Context.MODE_PRIVATE)
        reloadPreferences()
    }

    fun reloadPreferences() {
        mutable.value = preferences?.getBoolean("auto", false) == true
    }

    fun setEnabled(value: Boolean) {
        val prefs = preferences ?: return
        prefs.edit().putBoolean("auto", value).apply()
        mutable.value = value
    }

    fun save(clip: DetectedTextClip, metadata: ReceivedTextWav) {
        val dir = checkNotNull(directory)
        clip.retain()
        try {
            worker.execute {
                try {
                    check(dir.isDirectory || dir.mkdirs() || dir.isDirectory) {
                        "Cannot open audio directory."
                    }
                    if (!cleaned) {
                        // Recover our own unpublished files after a previous process died.
                        dir.listFiles { f ->
                                f.name.startsWith("spectro-") &&
                                    f.name.endsWith(".wav.partial") &&
                                    !f.name.startsWith(prefix)
                            }
                            ?.forEach { it.delete() }
                        cleaned = true
                    }
                    archive(clip, metadata, dir)
                    clip.saveStatus.value = "WAV saved to Library"
                } catch (e: Exception) {
                    failed(clip, e.message ?: "File write failed.")
                } finally {
                    clip.release()
                }
            }
        } catch (_: RejectedExecutionException) {
            clip.release()
            failed(clip, "WAV save queue is full.")
        }
    }

    private fun failed(clip: DetectedTextClip, reason: String) {
        val message = "Could not save spectrogram WAV: $reason"
        clip.saveStatus.value = message
        error(message)
    }

    private fun archive(clip: DetectedTextClip, metadata: ReceivedTextWav, dir: File) {
        val frames = clip.frames.value
        check(frames > 0 && clip.file.length() == frames * 2) { "Incomplete received audio." }
        if (dir.usableSpace < frames * 2 + 8L * 1024 * 1024)
            throw IOException("Insufficient recording storage.")
        val buffer = ByteArray(32768)
        DataInputStream(clip.file.inputStream().buffered()).use { source ->
            var first = 0L
            while (first < frames) {
                // Every file must fit the receiver's 30-minute player/import limit.
                val count = minOf(frames - first, 8000L * 1800)
                val part =
                    metadata.copy(
                        onset = (metadata.onset - first).coerceIn(0, count - 1),
                        startedAt = metadata.startedAt + first / 8,
                    )
                val id = UUID.randomUUID()
                val destination =
                    File(dir, "Spectrogram-${metadata.hz}Hz-${part.startedAt}-$id.wav")
                val temp = File(dir, "$prefix$id.wav.partial")
                try {
                    PcmWavWriter(temp, 8000).use { out ->
                        while (out.frames < count) {
                            val n = minOf((count - out.frames) * 2, buffer.size.toLong()).toInt()
                            source.readFully(buffer, 0, n)
                            out.writePcm16Le(buffer, n)
                        }
                        out.finish(receivedText = part)
                    }
                    Files.move(temp.toPath(), destination.toPath(), StandardCopyOption.ATOMIC_MOVE)
                } finally {
                    temp.delete()
                }
                first += count
            }
        }
    }
}
