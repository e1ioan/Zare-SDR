package dev.carpathian.sdr

import dev.carpathian.sdr.core.*
import java.io.File
import kotlinx.coroutines.flow.update

internal fun RadioController.captureSigMf(file: File, durationSeconds: Int) =
    synchronized(this) {
        userCommands.requireUnlocked()
        cancelChannelWork("SigMF recording started")
        require(file.extension == "sigmf") { "New IQ recordings must use SigMF" }
        require(durationSeconds in ReferenceIq.CAPTURE_DURATIONS)
        val s = session ?: return@synchronized
        val current = state.value
        if (!s.alive.get() || current.capturing || current.replay) return@synchronized
        if (
            s.requestedCenter.get() != 0L ||
                s.requestedGain.get() != null ||
                System.nanoTime() < s.settleUntil
        ) {
            message("Wait for tuning to finish, then record SigMF")
            return@synchronized
        }
        val format = s.source.capabilities.sampleFormat
        val samples = current.config.sampleRate * durationSeconds.toLong()
        require(format in setOf(SampleFormat.CU8, SampleFormat.CS16_LE))
        val manualToken = dmr.autoRecorder?.manualCapture(true)
        val finished: (Boolean, String) -> Unit = { _, result ->
            log(result)
            synchronized(this) {
                dmr.autoRecorder?.manualCapture(false, manualToken)
                if (session === s) {
                    s.capture.set(null)
                    mutable.update { it.copy(capturing = false, captureStatus = result) }
                }
            }
        }
        val capture =
            try {
                SigMfCapture(
                    file,
                    format,
                    current.config.sampleRate,
                    samples,
                    s.source.capabilities.maxComplexSamplesPerBlock,
                    s.source.capabilities.name,
                    "Zare ${BuildConfig.VERSION_NAME}",
                    current.receiver,
                    current.config.frequencyHz,
                    current.channelOffsetHz,
                    s.source.capabilities,
                    finished,
                )
            } catch (error: Exception) {
                dmr.autoRecorder?.manualCapture(false, manualToken)
                throw error
            }
        s.capture.set(capture)
        mutable.update {
            it.copy(capturing = true, captureStatus = "Recording $durationSeconds s of SigMF…")
        }
        log(
            "IQ CAPTURE armed $format rate=${current.config.sampleRate} samples=$samples simulated=${current.simulated}"
        )
    }
