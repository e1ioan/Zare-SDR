package dev.carpathian.sdr

import dev.carpathian.sdr.core.*

data class RadioState(
    val rsp: Boolean = false,
    val usbInputDiagnostics: String = "",
    val sourceId: Long = 0,
    val running: Boolean = false,
    val status: String = "Idle",
    val simulated: Boolean = false,
    val iqFormat: SampleFormat = SampleFormat.CU8,
    val config: RadioConfig = RadioConfig(),
    val seconds: Double = 0.0,
    val samples: Long = 0,
    val measuredMsps: Double = 0.0,
    val stalls: Long = 0,
    val maxGapMs: Double = 0.0,
    val skippedFrames: Long = 0,
    val connections: Int = 0,
    val errors: Int = 0,
    val receiver: ReceiverSettings = ReceiverSettings.DEFAULT,
    val channelDbfs: Float = -140f,
    val squelchOpen: Boolean = true,
    val volume: Float = 0.35f,
    val muted: Boolean = false,
    val audioFeedCalls: Long = 0,
    val audioFeedNanos: Long = 0,
    val audioFeedMaxNanos: Long = 0,
    val audioFeedOver1ms: Long = 0,
    val iqCallbackRejected: Long = 0,
    val audioSuspended: Boolean = false,
    val audioRecovering: Boolean = false,
    val audioStatus: String = "WFM mono · 50 µs de-emphasis",
    val audioQueuedMs: Double = 0.0,
    val audioUnderruns: Long = 0,
    val audioOverruns: Long = 0,
    val audioXruns: Long = 0,
    val audioClockPpm: Long = 0,
    val audioIqDropped: Long = 0,
    val capturing: Boolean = false,
    val captureStatus: String = "No capture yet",
    val replay: Boolean = false,
    val audioRecording: Boolean = false,
    val audioFinalizing: Boolean = false,
    val recordingFrames: Long = 0,
    val recordingStatus: String = "No audio recording yet",
    val waterfallVersion: Long = 0,
    val displayLevels: DisplayLevels = DisplayLevels(),
    val rfSignal: RfSignal = RfSignal(),
    val sourceCapabilities: Capabilities? = null,
    val programmedControls: Map<String, Int> = emptyMap(),
    val rfControlStatus: String? = null,
    val rfControls: List<DeviceControl> = emptyList(),
    val rfSampleRates: List<Int> = emptyList(),
    val digitalAgcOffRequested: Boolean = false,
    val precisionTracking: Boolean = false,
    val channelOffsetHz: Int = 0,
    val tuningLocked: Boolean = false,
    val bins: FloatArray = FloatArray(2048) { -120f },
    val spectrumBins: FloatArray = FloatArray(2048) { -120f },
    val pooledIq: Boolean = false,
) {
    internal val tuningRangeHz: LongRange
        get() {
            if (!replay)
                return sourceCapabilities?.frequencyRangeHz ?: FrequencyInput.RADIO_RANGE_HZ
            val offset = (usableBandwidthHz / 2 - 125000).coerceAtLeast(0)
            return (config.frequencyHz - offset).coerceAtLeast(1)..(config.frequencyHz + offset)
        }

    internal val usableBandwidthHz: Int
        get() =
            minOf(
                config.sampleRate,
                sourceCapabilities?.modeFor(config)?.usableBandwidthHz ?: config.sampleRate,
            )

    /** Only CU8 sessions may update the legacy rate and gain settings. */
    internal val usesCu8Controls: Boolean
        get() = running && !rsp && iqFormat == SampleFormat.CU8
}
