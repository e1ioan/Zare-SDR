package dev.carpathian.sdr.core

import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.LockSupport

/** Common service metadata for legacy IQ and portable replay. */
interface RecordedIqSource : SdrSource {
    val replayConfig: RadioConfig
    val replayReceiver: ReceiverSettings? get() = null
    val replayOffsetHz: Int get() = 0
    val replayUtcMillis: Long?

    fun sampleZeroUtcAt(first: Long): Long? = replayUtcMillis

    val replaySimulated: Boolean
        get() = false

    val recordingPath: String
}

class SigMfReplaySource(
    private val file: File,
    private val contents: SigMfArchive.Contents = SigMfArchive.inspect(file),
) : RecordedIqSource {
    private val recording = contents.recording
    private val initial = recording.segments.first()
    private val closed = AtomicBoolean()
    override val replayConfig = RadioConfig(initial.centerHz, recording.sampleRate)

    private fun sampleZero(segment: SigMf.Segment) =
        segment.time
            ?.minusSeconds(segment.globalIndex / recording.sampleRate)
            ?.minusNanos(
                segment.globalIndex % recording.sampleRate * 1_000_000_000L / recording.sampleRate
            )
            ?.toEpochMilli()

    override val replayUtcMillis
        get() = sampleZero(initial)

    // An unlocated break invalidates wall time until another dated capture. A
    // known jump in global indices preserves the mapping; never use playback time.
    override fun sampleZeroUtcAt(first: Long): Long? {
        val segments = recording.segments
        val found = segments.binarySearchBy(first) { it.globalIndex }
        var i = if (found >= 0) found else -found - 2
        while (i >= 0) {
            val current = segments[i]
            if (current.time != null) return sampleZero(current)
            if (i == 0) return null
            val prior = segments[i - 1]
            if (
                current.gapReason != null &&
                    current.globalIndex - prior.globalIndex ==
                        current.sampleStart - prior.sampleStart
            )
                return null
            i--
        }
        return null
    }

    override val replayReceiver
        get() = recording.receiver

    override val replayOffsetHz
        get() = recording.offsetHz

    override val recordingPath
        get() = file.absolutePath

    override val capabilities =
        Capabilities(
            name = "IQ REPLAY · SigMF",
            sampleFormat = recording.format,
            sampleRates = setOf(recording.sampleRate),
            frequencyRangeHz =
                recording.segments.minOf { it.centerHz }..recording.segments.maxOf { it.centerHz },
            modeOverrides =
                recording.segments
                    .distinctBy { it.centerHz }
                    .map { segment ->
                        QualifiedMode(
                            "recorded-${segment.centerHz}",
                            segment.centerHz..segment.centerHz,
                            recording.sampleRate,
                            fixedControls =
                                listOfNotNull(
                                    segment.adcResolution?.let {
                                        DeviceControl.Fixed(
                                            ADC_RESOLUTION_CONTROL,
                                            "IQ resolution",
                                            it,
                                        )
                                    }
                                ),
                            tunerFilterBandwidthHz = segment.usableBandwidthHz,
                        )
                    },
            maxComplexSamplesPerBlock = SigMf.REPLAY_BLOCK_COMPLEX,
            kind = SourceKind.REPLAY,
        )

    override fun validateConfig(config: RadioConfig) {
        require(config == replayConfig) { "Replay must start at the recorded configuration" }
    }

    override fun stream(config: RadioConfig, listener: SdrSource.Listener) {
        check(!closed.get())
        validateConfig(config)
        listener.onReady(capabilities.name)
        var sent = 0L
        val start = System.nanoTime()
        SigMfArchive.readBlocks(file, contents) { center, block ->
            if (closed.get()) return@readBlocks false
            // The first stored sample may start partway through the original stream.
            val reason = block.discontinuity ?: if (sent == 0L && block.firstComplexSample != 0L)
                "Recording starts at source sample ${block.firstComplexSample}" else null
            listener.onBlock(block.copy(discontinuity = reason, recordedCenterHz = center))
            sent += block.complexCount
            val deadline = start + sent * 1_000_000_000L / config.sampleRate
            while (!closed.get()) {
                val wait = deadline - System.nanoTime()
                if (wait <= 0L) break
                LockSupport.parkNanos(minOf(wait, 10_000_000L))
            }
            !closed.get()
        }
    }

    override fun tune(frequencyHz: Long) = error("Replay centers are fixed by the recording")
    override fun close() { closed.set(true) }
}
