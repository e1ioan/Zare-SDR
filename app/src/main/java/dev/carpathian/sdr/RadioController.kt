package dev.carpathian.sdr

import android.util.Log
import dev.carpathian.sdr.core.*
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

class RadioController(internal val decoders: DecoderCoordinator = DecoderCoordinator()) {
    init {
        dev.carpathian.sdr.core.decoders.PcmWork.clock =
            dev.carpathian.sdr.core.decoders.PcmWork.Clock(android.os.Debug::threadCpuTimeNanos)
    }

    // running=false is a stop request, not proof that the source's USB FD has closed.
    internal val acquisitionWorkers = AtomicInteger()
    internal val audioWorkers = AtomicInteger()
    val acquisitionIdle: Boolean
        get() = acquisitionWorkers.get() == 0

    val dmr = DmrCoordinator { userCommands.allows() }
    val rds = RdsCoordinator()
    val receivedTargets = ReceivedTargetRepository()
    val packets = PacketCoordinator(receivedTargets)
    val acars = AcarsCoordinator()
    // Pin measured frontend choices; old comparison preferences are intentionally ignored.
    val ais =
        IqPacketCoordinator(
            receivedTargets,
            dev.carpathian.sdr.core.decoders.ais.AisIqDecoder(AndroidIqRuntime),
            "ais",
        )
    val adsb =
        IqPacketCoordinator(
            receivedTargets,
            dev.carpathian.sdr.core.decoders.adsb.AdsbIqDecoder(AndroidIqRuntime),
            "adsb",
        )
    val rs41 =
        IqPacketCoordinator(
            receivedTargets,
            dev.carpathian.sdr.core.decoders.rs41.Rs41IqDecoder(AndroidIqRuntime),
            "rs41",
        )
    val ism =
        IqPacketCoordinator(
            receivedTargets,
            dev.carpathian.sdr.core.decoders.ism.IsmIqDecoder(AndroidIqRuntime),
            "ism",
        )
    @Volatile var onDecoderTuningChanged: ((DecoderTuning, Boolean) -> Unit)? = null
    internal val mutable = MutableStateFlow(RadioState())
    val state = mutable.asStateFlow()
    internal val channelAction = ThreadLocal.withInitial { false }
    internal val channelCommandRevision = AtomicLong()
    internal var cancelChannelActions: ((String) -> Unit)? = null
    internal val channelObservations = ChannelObservations()
    @Volatile internal var scanMuted = false
    internal val userCommands = RadioUserCommands {
        state.value.tuningLocked && channelAction.get() != true
    }
    @Volatile internal var audioSuspended = false
    internal val audioRouteRevision = AtomicLong()

    fun suspendAudio(value: Boolean) {
        audioSuspended = value
        session?.vfoPool?.signalControl()
        mutable.update { it.copy(audioSuspended = value) }
    }

    fun audioRouteChanged() {
        if (mutable.value.running) audioRouteRevision.incrementAndGet()
        session?.vfoPool?.signalControl()
    }

    private val logs = DiagnosticLog()
    val waterfall = WaterfallHistory(rows = ReceiverPlotScale.HISTORY_ROWS)
    private var restoredOnce = false
    internal var loadedConfigurationRevision: String? = null

    /** Cold-process restoration only. Never replace a live service or replay session. */
    @Synchronized
    fun restoreOnce(
        p: StationPreset,
        playerActive: Boolean = false,
        configurationRestored: Boolean = false,
    ) {
        if (restoredOnce && !configurationRestored) return
        restoredOnce = true
        if (state.value.running || playerActive) return
        mutable.update {
            it.copy(
                config = p.radio,
                channelOffsetHz = 0,
                replay = if (configurationRestored) false else it.replay,
                simulated = if (configurationRestored) false else it.simulated,
            )
        }
        applyReceiverSettings(p.receiver)
        setVolume(p.volume)
        setMuted(p.muted)
        lockTuning(p.locked)
    }

    internal data class ContinuousOffset(val token: Long, val offset: Int)

    @Volatile internal var continuousOffset: ContinuousOffset? = null
    internal var cancelSatelliteTracking: ((String) -> Unit)? = null
    internal var satelliteIdentity: String? = null

    internal fun cancelChannelWork(reason: String) {
        if (channelAction.get() != true) {
            channelCommandRevision.incrementAndGet()
            cancelChannelActions?.invoke(reason)
        }
    }

    internal fun cancelTracking(reason: String, cancelChannels: Boolean = true) {
        if (cancelChannels) cancelChannelWork(reason)
        cancelSatelliteTracking?.invoke(reason)
    }

    internal var sessionId = 0L
    @Volatile internal var volume = 0.35f
    @Volatile internal var muted = false
    internal val textMonitor = SpectrogramTextMonitor { userCommands.allows() }

    @Synchronized
    internal fun setTextMonitoring(
        enabled: Boolean,
        expectedSession: Long,
        expectedHz: Long,
        cache: java.io.File,
    ) {
        val s = session ?: return
        if (s.id != expectedSession) return
        if (!enabled) textMonitor.endSession(s.id)
        else if (
            s.alive.get() &&
                s.requestedCenter.get() == 0L &&
                s.centerHz.get() + channelOffset == expectedHz &&
                receiverSettings.mode == DemodMode.NFM
        ) {
            val current = mutable.value
            val source = if (current.replay) "REPLAY" else if (current.simulated) "TEST" else "USB"
            textMonitor.arm(s.id, expectedHz, cache, source)
        }
    }

    @Volatile
    internal var receiverSettings = ReceiverSettings.DEFAULT
        set(value) {
            if (value.mode != field.mode) session?.let { textMonitor.endSession(it.id) }
            field = value
        }

    @Volatile
    internal var channelOffset = 0
        set(value) {
            if (value != field) session?.let { textMonitor.endSession(it.id) }
            field = value
        }

    @Synchronized
    fun lockTuning(value: Boolean) {
        if (value) {
            channelCommandRevision.incrementAndGet()
            cancelTracking("Tuning locked", cancelChannels = false)
        }
        mutable.update { it.copy(tuningLocked = value) }
    }

    @Synchronized
    fun tuneChannel(offset: Int) {
        cancelTracking("Manual tuning")
        satelliteIdentity = null
        val current = mutable.value
        if (current.tuningLocked && channelAction.get() != true) return
        if (offset != channelOffset) {
            finishAudioRecording("Frequency changed")
            dmr.autoRecorder?.boundary("Frequency changed")
            session?.capture?.get()?.boundary("Listening frequency changed during capture")
        }
        val limit = (current.usableBandwidthHz / 2 - 125000).coerceAtLeast(0)
        if (offset != channelOffset) {
            rds.invalidate("Retuning")
            packets.host.invalidate("Retuning")
            acars.host.invalidate("Retuning")
            acars.iq.host.invalidate("Retuning")
            ais.invalidate("Retuning")
            adsb.invalidate("Retuning")
            rs41.invalidate("Retuning")
            ism.invalidate("Retuning")
            dmr.host.invalidate("Retuning")
        }
        onDecoderTuningChanged?.invoke(
            current
                .decoderTuning()
                .copy(frequencyHz = current.config.frequencyHz + offset.coerceIn(-limit, limit)),
            false,
        )
        channelOffset = offset.coerceIn(-limit, limit)
        mutable.update { it.copy(channelOffsetHz = channelOffset) }
    }

    fun setVolume(value: Float) {
        volume = value.coerceIn(0f, 1f)
        mutable.update { it.copy(volume = volume) }
    }

    fun setMuted(value: Boolean) {
        muted = value
        mutable.update { it.copy(muted = value) }
    }

    internal var session: ReceiverSession? = null

    /** Integration hook: the future tracking owner enables precision before NCO updates. */
    fun setPrecisionTracking(active: Boolean) {
        mutable.update { it.copy(precisionTracking = active) }
    }

    internal data class Recording(
        val capture: WavCapture,
        val settings: ReceiverSettings,
        val offset: Int,
        val center: Long,
        val sessionId: Long,
    )

    internal val recording = AtomicReference<Recording?>(null)

    // Deliberately budget only currently free bytes; do not count reclaimable caches
    // without reserving them. Writes are incremental and may still fail if storage changes.
    @android.annotation.SuppressLint("UsableSpace")
    @Synchronized
    fun startAudioRecording(directory: java.io.File, label: String = "") {
        if (!userCommands.allows()) return
        cancelChannelWork("Recording started")
        if (dmr.host.isEnabled()) {
            mutable.update {
                it.copy(recordingStatus = "Channel-audio WAV recording is unavailable during DMR")
            }
            return
        }
        val current = mutable.value
        if (
            !current.running ||
                session?.alive?.get() != true ||
                current.audioRecording ||
                current.audioFinalizing
        )
            return
        if (
            session?.requestedCenter?.get() != 0L ||
                System.nanoTime() < (session?.settleUntil ?: 0L)
        ) {
            mutable.update { it.copy(recordingStatus = "Wait for tuning to finish, then record") }
            return
        }
        try {
            check(directory.isDirectory || directory.mkdirs()) {
                "Cannot create recordings directory"
            }
            val available = directory.usableSpace
            check(available > 32_000_000) { "Less than 32 MB of free storage" }
            val limit = minOf(PcmWavWriter.MAX_FRAMES, (available - 16_000_000 - 44) / 2)
            val stamp =
                java.time.LocalDateTime.now(java.time.ZoneOffset.UTC)
                    .format(java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss-SSS"))
            val source = if (current.replay) "REPLAY" else if (current.simulated) "TEST" else "USB"
            val suffix = LibraryFiles.label(label).let { if (it.isBlank()) "" else "-$it" }
            val destination =
                java.io.File(
                    directory,
                    "Zare-$stamp-${current.config.frequencyHz+current.channelOffsetHz}Hz-${current.receiver.mode}-$source$suffix.wav",
                )
            mutable.update {
                it.copy(
                    audioRecording = true,
                    audioFinalizing = false,
                    recordingFrames = 0,
                    recordingStatus = "Recording WAV…",
                )
            }
            val capture =
                WavCapture(
                    destination,
                    maxFrames = limit,
                    progress = { frames -> mutable.update { it.copy(recordingFrames = frames) } },
                ) { file, result ->
                    synchronized(this) {
                        recording.set(null)
                        mutable.update {
                            it.copy(
                                audioRecording = false,
                                audioFinalizing = false,
                                recordingStatus = result,
                            )
                        }
                        log("WAV END ${file?.name ?: "no file"} $result")
                    }
                }
            recording.set(
                Recording(
                    capture,
                    current.receiver,
                    current.channelOffsetHz,
                    current.config.frequencyHz,
                    session!!.id,
                )
            )
            log("WAV START ${destination.name} 64000Hz mono PCM16 before playback controls")
        } catch (e: Exception) {
            mutable.update {
                it.copy(
                    audioRecording = false,
                    audioFinalizing = false,
                    recordingStatus = "Cannot record WAV: ${e.message}",
                )
            }
            log("WAV ERROR ${e.message}")
        }
    }

    @Synchronized
    fun finishAudioRecording(reason: String = "Recording stopped") {
        recording.get()?.capture?.finish(reason)
        if (mutable.value.audioRecording)
            mutable.update {
                it.copy(
                    audioRecording = false,
                    audioFinalizing = true,
                    recordingStatus = "Saving WAV…",
                )
            }
    }

    // App diagnostics intentionally use Android Log; Timber belongs to MapLibre.
    @android.annotation.SuppressLint("LogNotTimber")
    @Synchronized
    fun log(message: String) {
        val line = "${java.time.LocalTime.now(java.time.ZoneOffset.UTC).withNano(0)} $message"
        logs.add(line)
        Log.i("Zare", message)
    }

    internal fun consumerPerformance(): String =
        buildString {
                session?.let { s ->
                    s.wp1Summary.get()?.let { appendLine(it) }
                    listOf(
                            s.adsbPool?.summary,
                            s.aisPool?.summary,
                            s.rs41Pool?.summary,
                            s.ismPool?.summary,
                            s.acarsPool?.summary,
                            s.dmrPool?.summary,
                        )
                        .filterNotNull()
                        .forEach { appendLine(it) }
                    val balloon = BalloonRuntime.host.state.value
                    if (balloon.enabled)
                        appendLine(
                            "Balloon worker CPU ${balloon.workerCpuPercent?.let { "$it%" } ?: "pending"} · " +
                                "output drops ${balloon.workerStats.getOrNull(0) ?: 0} · missing IQ samples ${balloon.workerStats.getOrNull(5) ?: 0}"
                        )
                }
                val pcm = dev.carpathian.sdr.core.decoders.PcmWork
                for ((id, c) in
                    listOf(
                        "RDS" to pcm.rds,
                        "APRS" to pcm.aprs,
                        "ACARS audio" to pcm.acars,
                        "SSTV" to pcm.sstv,
                    )) appendLine(
                    "$id CPU ${c.cpuNs.get()/1000000} ms · input drops ${c.inputDrops.get()} (process total)"
                )
            }
            .trimEnd()

    @Synchronized
    fun exportLog(): String = buildString {
        appendLine(
            "Zare ${BuildConfig.VERSION_NAME} | ${android.os.Build.MODEL} | Android ${android.os.Build.VERSION.RELEASE} API ${android.os.Build.VERSION.SDK_INT}"
        )
        val current = mutable.value
        appendLine("Spectrogram text: ${textMonitor.diagnostics}")
        appendLine(rds.snapshot().diagnosticText())
        session?.let { s ->
            rds.endedSnapshot("receiver-${s.id}")?.let {
                appendLine("RDS at stop #${s.id} ${it.diagnosticText()}")
            }
        }
        appendLine(
            "Session #${session?.id ?: 0} mode=${if(current.replay) "REPLAY" else if(current.simulated) "TEST" else "USB"} ${current.config}; running=${current.running}"
        )
        session?.let { s ->
            appendLine(s.spectrumSummary.get())
            s.wp1Summary.get()?.let { appendLine(it) }
            s.rspStartupCheckpoint.get()?.let { append(it) }
            s.acarsPool?.summary?.let { appendLine(it) }
            s.aisPool?.summary?.let { appendLine(it) }
            appendLine(
                "Source contract=${s.source.capabilities.sampleFormat} maxBlock=${s.source.capabilities.maxComplexSamplesPerBlock} complex; phase=${s.acquisition.phase}; rejected=${s.acquisition.rejectedBlocks}; explicit discontinuities=${s.acquisition.explicitDiscontinuities}"
            )
        }
        appendLine(consumerPerformance())
        appendLine("Receiver=${current.receiver}")
        appendLine(
            "Audio channelDbfs=${current.channelDbfs} squelchOpen=${current.squelchOpen} " +
                "muted=${current.muted} volume=${current.volume} suspended=${current.audioSuspended}"
        )
        appendLine(
            "Channel offset=${current.channelOffsetHz} Hz; center=${current.config.frequencyHz} Hz; hardware recenters when needed."
        )
        appendLine(
            if (current.rsp)
                "RSP CS16 throughput; counter gaps and software drops reported separately below. Retunes have unknown-duration boundaries."
            else if (session?.source?.capabilities?.sampleFormat == SampleFormat.CS16_LE)
                "Synthetic CS16 throughput; no hardware source."
            else
                "CU8 throughput only. Hardware sample loss UNKNOWN. Stalls are read gaps >250ms, not proven dropouts."
        )
        appendLine(
            "dip=discontinuity markers; gap=intentional retune silence; starve=unexpected audio starvation events; pcmDrop=PCM frames; iqDrop=complex samples. gapMax=read gap incl. backpressure."
        )
        val feed = state.value
        appendLine(
            "IQ pool push calls=${feed.audioFeedCalls} wallAvgMs=${if(feed.audioFeedCalls>0)feed.audioFeedNanos/1e6/feed.audioFeedCalls else 0.0} wallMaxMs=${feed.audioFeedMaxNanos/1e6} callsOver1ms=${feed.audioFeedOver1ms}; includes configuration and copying, not a hardware-loss counter"
        )
        appendLine("IQ callback malformed blocks=${state.value.iqCallbackRejected}")
        if (feed.usbInputDiagnostics.isNotBlank()) appendLine(feed.usbInputDiagnostics)
        appendLine(iqDiagnosticsText("AIS", ais.host.snapshot()))
        session?.adsbPool?.summary?.let { appendLine(it) }
        appendLine(iqDiagnosticsText("ADSB", adsb.host.snapshot()))
        session?.ismPool?.summary?.let { appendLine(it) }
        appendLine(iqDiagnosticsText("ISM", ism.host.snapshot()))
        val sensorState = ism.host.snapshot()
        appendLine(
            "ISM=${sensorState.status} enabled=${sensorState.enabled} retained=${sensorState.reports.size} dropped=${sensorState.dropped} outputEvictions=${sensorState.evicted}"
        )
        session?.rs41Pool?.summary?.let { appendLine(it) }
        appendLine(iqDiagnosticsText("RS41", rs41.host.snapshot()))
        val sondeState = rs41.host.snapshot()
        appendLine(
            "RS41=${sondeState.status} enabled=${sondeState.enabled} retained=${sondeState.reports.size} dropped=${sondeState.dropped} outputEvictions=${sondeState.evicted}"
        )
        val aisState = ais.host.snapshot()
        appendLine(
            "AIS=${aisState.status} enabled=${aisState.enabled} retained=${aisState.reports.size} dropped=${aisState.dropped} outputEvictions=${aisState.evicted}"
        )
        appendLine(iqDiagnosticsText("ACARS", acars.iq.host.snapshot()))
        appendLine(
            "UTC export=${java.time.Instant.now()}; periodic summaries every 60s; counters cumulative; RF END rate=session average."
        )
        append(logs.text())
    }

    fun message(text: String) {
        log(text)
        mutable.update { it.copy(status = text) }
    }

    /** Starts the shared receiver pipeline with the source’s native sample format. */
    @Synchronized
    fun start(
        source: SdrSource,
        config: RadioConfig,
        simulated: Boolean,
        initialOffset: Int? = null,
    ) {
        cancelTracking("Source changed")
        satelliteIdentity = null
        startReceiverStream(source, config, simulated, initialOffset)
    }

    @Synchronized
    fun selectFrequency(frequency: Long, forceCenter: Boolean = false) {
        cancelTracking("Manual tuning")
        satelliteIdentity = null
        val s = session ?: return
        val current = mutable.value
        if (!s.alive.get() || (current.tuningLocked && channelAction.get() != true)) return
        if (
            !current.replay &&
                current.config.sampleRate !in s.source.capabilities.sampleRatesAt(frequency)
        ) {
            message("Frequency unavailable at the current sample rate. Stop to change rate.")
            return
        }
        if (
            current.rsp &&
                frequency == current.config.frequencyHz &&
                channelOffset == 0 &&
                s.requestedCenter.get() == 0L
        )
            return
        if (frequency != current.config.frequencyHz + channelOffset || forceCenter)
            finishAudioRecording("Frequency changed")
        if (s.requestedCenter.get() != 0L) {
            onDecoderTuningChanged?.invoke(current.decoderTuningAt(frequency, frequency), false)
            rds.invalidate("Retuning")
            packets.host.invalidate("Retuning")
            acars.host.invalidate("Retuning")
            acars.iq.host.invalidate("Retuning")
            ais.invalidate("Retuning")
            adsb.invalidate("Retuning")
            rs41.invalidate("Retuning")
            ism.invalidate("Retuning")
            dmr.host.invalidate("Retuning")
            s.requestHardwareCenter(frequency)
            return
        }
        val offset = frequency - current.config.frequencyHz
        if (!forceCenter && kotlin.math.abs(offset) <= current.usableBandwidthHz / 2 - 125000) {
            tuneChannel(offset.toInt())
            return
        }
        if (!s.source.capabilities.canRetune) {
            message("This source has no IQ at the selected frequency")
            return
        }
        onDecoderTuningChanged?.invoke(current.decoderTuningAt(frequency, frequency), false)
        s.capture.get()?.boundary("hardware retuned before capture finished")
        rds.invalidate("Retuning")
        packets.host.invalidate("Retuning")
        acars.host.invalidate("Retuning")
        acars.iq.host.invalidate("Retuning")
        ais.invalidate("Retuning")
        adsb.invalidate("Retuning")
        rs41.invalidate("Retuning")
        ism.invalidate("Retuning")
        dmr.host.invalidate("Retuning")
        s.requestHardwareCenter(frequency)
    }

    @Synchronized
    internal fun fail(s: ReceiverSession, message: String) {
        if (session !== s || !s.alive.getAndSet(false)) return
        cancelTracking("Receiver failed")
        s.stopPoolRoutes()
        rds.endSource("receiver-${s.id}")
        packets.host.endSource("receiver-${s.id}", false)
        acars.host.endSource("receiver-${s.id}", false)
        acars.iq.host.endSource("receiver-${s.id}", false)
        ais.host.endSource("receiver-${s.id}", false)
        adsb.host.endSource("receiver-${s.id}", false)
        rs41.host.endSource("receiver-${s.id}", false)
        ism.host.endSource("receiver-${s.id}", false)
        dmr.host.endSource("receiver-${s.id}", false)
        finishAudioRecording("Receiver failed")
        dmr.autoRecorder?.boundary("Receiver failed", true)
        s.capture.get()?.cancel("receiver failed")
        s.acquisition.close()
        log("ERROR $message")
        mutable.update { it.copy(status = message, running = false, errors = it.errors + 1) }
    }

    @Synchronized
    fun stop(reason: String = "Stopped") {
        cancelTracking(reason)
        session?.stopPoolRoutes()
        dmr.autoRecorder?.boundary(reason)
        val s = session
        if (s == null) rds.invalidate("Stopped") else rds.endSource("receiver-${s.id}")
        packets.host.invalidate("Stopped")
        acars.host.invalidate("Stopped")
        acars.iq.host.invalidate("Stopped")
        ais.invalidate("Stopped")
        adsb.invalidate("Stopped")
        rs41.invalidate("Stopped")
        ism.invalidate("Stopped")
        dmr.host.invalidate("Stopped")
        finishAudioRecording(reason)
        if (s == null || !s.alive.getAndSet(false)) return
        s.capture.get()?.cancel(reason)
        s.acquisition.close()
        log("STOP $reason")
        mutable.update { it.copy(running = false, status = reason) }
        // Keep identity until worker final stats arrive; new start replaces it.
    }
}
