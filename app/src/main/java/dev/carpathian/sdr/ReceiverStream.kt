package dev.carpathian.sdr

import dev.carpathian.sdr.core.*
import dev.carpathian.sdr.core.decoders.adsb.AdsbIqEngine
import dev.carpathian.sdr.core.decoders.ais.AisIqEngine
import dev.carpathian.sdr.core.decoders.ism.IsmIqEngine
import dev.carpathian.sdr.core.decoders.rs41.Rs41IqEngine
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.LockSupport
import kotlin.concurrent.thread
import kotlinx.coroutines.flow.update

/** Called under the controller's start lock. Worker lifetime stays service-owned. */
internal fun RadioController.startReceiverStream(
    source: SdrSource,
    config: RadioConfig,
    simulated: Boolean,
    initialOffset: Int? = null,
) {
    val replay = source as? RecordedIqSource
    val initialReceiver = replay?.replayReceiver ?: receiverSettings
    check(acquisitionIdle && audioWorkers.get() == 0) {
        "Wait for the previous receiver to finish closing"
    }
    val rsp = source as? RspSource
    val acquisition =
        try {
            AcquisitionSession(source, config, dev.carpathian.sdr.core.ReceiverInput.from(source))
        } catch (e: Exception) {
            source.close()
            throw e
        }
    stop("Starting new session")
    receiverSettings = initialReceiver
    channelOffset =
        replay?.replayOffsetHz
            ?: initialOffset
            ?: if (
                acars.isEnabled() &&
                    acars.planId != "single" &&
                    acars.preset.value
                        .acarsPlan()
                        .acceptsPool(config.sampleRate, config.frequencyHz)
            )
                (acars.preset.value.channelsHz.first() - config.frequencyHz).toInt()
            else 0
    val wp1 =
        try {
            Wp1Stream(
                config.sampleRate,
                source.capabilities.maxComplexSamplesPerBlock,
                config.frequencyHz,
                channelOffset,
                initialReceiver,
            )
        } catch (e: Exception) {
            acquisition.close()
            throw e
        }
    val s =
        ReceiverSession(acquisition, ++sessionId, AtomicLong(config.frequencyHz), wp1) {
            textMonitor.endSession(it)
        }
    session = s
    val rdsSource = "receiver-${s.id}"
    val m17 = m17Route(s, config, replay)
    val m17Wake = m17::signalControl
    M17Runtime.wake = m17Wake
    val ysf = ysfRoute(s, config, replay)
    val ysfWake = ysf::signalControl
    YsfRuntime.wake = ysfWake
    val dstar = dstarRoute(s, config, replay)
    val dstarWake = dstar::signalControl
    DstarRuntime.wake = dstarWake
    val balloonRoute = balloonRoute(s, config, replay)
    rds.beginSource(rdsSource)
    packets.host.beginSource(rdsSource)
    val acarsRoute =
        wp1.takeIf { dev.carpathian.sdr.core.ProcessingRates.acars(config.sampleRate) }
            ?.let {
                AcarsPoolRoute(
                    rdsSource,
                    replay?.replayUtcMillis,
                    AcarsPoolRoute.native(it.handle),
                    selection = {
                        val center = s.centerHz.get()
                        acars.poolSelection(rdsSource, config.sampleRate, center)?.takeIf {
                            val bandwidth =
                                source.capabilities
                                    .modeFor(config.copy(frequencyHz = center))
                                    ?.tunerFilterBandwidthHz ?: config.sampleRate
                            it.plan.channelsHz.all { hz ->
                                kotlin.math.abs(hz - center) <=
                                    minOf(bandwidth, config.sampleRate) / 2L - 32_000
                            }
                        }
                    },
                    currentInput = s::isPoolInputCurrent,
                    publish = { ticket, output, current ->
                        acars.iq.host.publishExternal(rdsSource, ticket, output, current)
                    },
                    onError = { log("ACARS pool: $it") },
                )
            }
    val dmrRoute =
        wp1.takeIf { dev.carpathian.sdr.core.ProcessingRates.vfo(config.sampleRate) }
            ?.let {
                val blockComplex = source.capabilities.maxComplexSamplesPerBlock
                val queueBlocks =
                    dev.carpathian.sdr.core.ProcessingRates.queueBlocks(
                        config.sampleRate,
                        blockComplex,
                    )
                DmrPoolRoute(
                    dmr.host,
                    rdsSource,
                    it.handle,
                    config.sampleRate,
                    queueBlocks,
                    s.centerHz::get,
                    { channelOffset },
                    s::isPoolInputCurrent,
                    ::log,
                    AndroidIqRuntime,
                )
            }
    s.dmrPool = dmrRoute
    s.acarsPool = acarsRoute
    acars.beginIqSource(rdsSource, acarsRoute)
    ais.host.beginSource(rdsSource)
    val aisRoute =
        wp1.takeIf { dev.carpathian.sdr.core.ProcessingRates.coarse(config.sampleRate) }
            ?.let {
                val blockComplex = source.capabilities.maxComplexSamplesPerBlock
                val queueBlocks =
                    dev.carpathian.sdr.core.ProcessingRates.queueBlocks(
                        config.sampleRate,
                        blockComplex,
                    )
                AisPoolRoute(
                    rdsSource,
                    replay?.replayUtcMillis,
                    it.handle,
                    queueBlocks,
                    selection = {
                        val ticket = ais.host.ticket()
                        val center = s.centerHz.get()
                        if (
                            s.alive.get() &&
                                s.requestedCenter.get() == 0L &&
                                AisIqEngine.acceptsPool(config.sampleRate, center) &&
                                ais.host.wants(rdsSource, ticket)
                        )
                            AisPoolRoute.Selection(ticket, config.sampleRate, center)
                        else null
                    },
                    currentInput = s::isPoolInputCurrent,
                    publish = { ticket, output, current ->
                        ais.host.publishExternal(rdsSource, ticket, output, current)
                    },
                    runtime = AndroidIqRuntime,
                    onError = { log("AIS pool: $it") },
                )
            }
    s.aisPool = aisRoute
    ais.signalRoute = aisRoute?.let { it::signalControl }
    adsb.host.beginSource(rdsSource)
    val adsbRoute =
        if (AdsbIqEngine.scannerRate(config.sampleRate) != null) {
            AdsbPoolRoute(
                rdsSource,
                { first -> replay?.sampleZeroUtcAt(first) },
                wp1.handle,
                adsbQueueBlocks(config.sampleRate, source.capabilities.maxComplexSamplesPerBlock),
                selection = {
                    val ticket = adsb.host.ticket()
                    val center = s.centerHz.get()
                    if (
                        s.alive.get() &&
                            s.requestedCenter.get() == 0L &&
                            s.requestedGain.get() == null &&
                            decoderSupports(
                                "ADSB",
                                state.value.decoderTuningAt(
                                    center + channelOffset,
                                    center,
                                    config.sampleRate,
                                ),
                            ) &&
                            adsb.host.wants(rdsSource, ticket)
                    )
                        AdsbPoolRoute.Selection(ticket, config.sampleRate, center)
                    else null
                },
                currentInput = s::isPoolInputCurrent,
                publish = { ticket, output, current ->
                    adsb.host.publishExternal(rdsSource, ticket, output, current)
                },
                runtime = AndroidIqRuntime,
                onError = { log("ADS-B pool: $it") },
            )
        } else null
    s.adsbPool = adsbRoute
    val adsbSignal = adsbRoute?.let { it::signalControl }
    adsb.signalRoute = adsbSignal
    rs41.host.beginSource(rdsSource)
    val rs41Route =
        if (dev.carpathian.sdr.core.ProcessingRates.coarse(config.sampleRate)) {
            val queueBlocks =
                dev.carpathian.sdr.core.ProcessingRates.queueBlocks(
                    config.sampleRate,
                    source.capabilities.maxComplexSamplesPerBlock,
                )
            Rs41PoolRoute(
                rdsSource,
                replay?.replayUtcMillis,
                wp1.handle,
                queueBlocks,
                selection = {
                    val ticket = rs41.host.ticket()
                    val center = s.centerHz.get()
                    if (
                        s.alive.get() &&
                            s.requestedCenter.get() == 0L &&
                            s.requestedGain.get() == null &&
                            Rs41IqEngine.acceptsPool(config.sampleRate, center) &&
                            rs41.host.wants(rdsSource, ticket)
                    )
                        Rs41PoolRoute.Selection(ticket, config.sampleRate, center)
                    else null
                },
                currentInput = s::isPoolInputCurrent,
                publish = { ticket, output, current ->
                    rs41.host.publishExternal(rdsSource, ticket, output, current)
                },
                runtime = AndroidIqRuntime,
                onError = { log("RS41 pool: $it") },
            )
        } else null
    s.rs41Pool = rs41Route
    val rs41Signal = rs41Route?.let { it::signalControl }
    rs41.signalRoute = rs41Signal
    ism.host.beginSource(rdsSource)
    val ismRoute =
        if (dev.carpathian.sdr.core.ProcessingRates.ism(config.sampleRate)) {
            val queueBlocks =
                dev.carpathian.sdr.core.ProcessingRates.queueBlocks(
                    config.sampleRate,
                    source.capabilities.maxComplexSamplesPerBlock,
                )
            IsmPoolRoute(
                rdsSource,
                replay?.replayUtcMillis,
                wp1.handle,
                queueBlocks,
                selection = {
                    val ticket = ism.host.ticket()
                    val center = s.centerHz.get()
                    if (
                        s.alive.get() &&
                            s.requestedCenter.get() == 0L &&
                            s.requestedGain.get() == null &&
                            IsmIqEngine.acceptsPool(config.sampleRate, center) &&
                            ism.host.wants(rdsSource, ticket)
                    )
                        IsmPoolRoute.Selection(
                            ticket,
                            config.sampleRate,
                            center,
                            source.capabilities
                                .modeFor(config.copy(frequencyHz = center))
                                ?.tunerFilterBandwidthHz ?: config.sampleRate,
                        )
                    else null
                },
                currentInput = s::isPoolInputCurrent,
                publish = { ticket, output, current ->
                    ism.host.publishExternal(rdsSource, ticket, output, current)
                },
                runtime = AndroidIqRuntime,
                onError = { log("ISM pool: $it") },
            )
        } else null
    s.ismPool = ismRoute
    val ismSignal = ismRoute?.let { it::signalControl }
    ism.signalRoute = ismSignal
    dmr.host.beginSource(rdsSource, usePool = dmrRoute != null)
    val decoderToken =
        decoders.beginSource(
            if (replay != null) "IQ replay" else if (simulated) "Test" else "USB",
            replay?.recordingPath.orEmpty(),
        )
    waterfall.reset()
    onDecoderTuningChanged?.invoke(
        DecoderTuning(
            config.frequencyHz + channelOffset,
            config.sampleRate,
            receiverSettings.mode,
            config.frequencyHz,
            format = source.capabilities.sampleFormat,
            pooledIq = true,
            usableBandwidthHz =
                minOf(
                    config.sampleRate,
                    source.capabilities.modeFor(config)?.tunerFilterBandwidthHz ?: config.sampleRate,
                ),
        ),
        true,
    )
    val previous = mutable.value
    mutable.value =
        RadioState(
            rsp = rsp != null,
            pooledIq = true,
            sourceId = s.id,
            running = true,
            status = "Opening audio…",
            simulated = simulated,
            iqFormat = source.capabilities.sampleFormat,
            config = config,
            sourceCapabilities = source.capabilities,
            rfControls = source.capabilities.controls(config),
            rfSampleRates = source.capabilities.sampleRatesAt(config.frequencyHz),
            connections = previous.connections,
            errors = previous.errors,
            volume = volume,
            muted = muted,
            audioSuspended = audioSuspended,
            tuningLocked = previous.tuningLocked,
            receiver = receiverSettings,
            channelOffsetHz = channelOffset,
            replay = replay != null,
            captureStatus = previous.captureStatus,
            waterfallVersion = waterfall.version,
            audioFinalizing = previous.audioFinalizing,
            recordingFrames = previous.recordingFrames,
            recordingStatus = previous.recordingStatus,
        )
    log("START #${s.id} ${source.capabilities.name} $config path=WP1")
    startReceiverAudio(s, rdsSource, decoderToken)
    startReceiverSpectrum(s, config)
    acquisitionWorkers.incrementAndGet()
    thread(name = "sdr-acquisition") {
        var start = 0L
        var last = 0L
        var report = 0L
        val measured = source as? MeasuredUsbSource
        var readyCheck: RateCheckPoint? = null
        var endWall = 0L
        var endCpu = 0L
        var streamFailed = false
        fun checkPoint(wallNs: Long, cpuMs: Long) =
            RateCheckPoint(
                checkNotNull(measured).lossCounters(),
                Wp1Native.rateCounters(wp1.handle),
                wallNs,
                cpuMs,
            )
        var previousSamples = 0L
        var naturalIqEnd = false
        var nextLog = 0L
        var retunes = 0L
        var samples = 0L
        var stalls = 0L
        var maxGap = 0L
        fun report(now: Long, final: Boolean = false) {
            if (start == 0L) return
            val rate =
                (samples - previousSamples).toDouble() / (now - report).coerceAtLeast(1) * 1000
            synchronized(this) {
                if (session === s)
                    mutable.update {
                        it.copy(
                            seconds = (now - start) / 1e9,
                            samples = samples,
                            usbInputDiagnostics =
                                rsp?.diagnostics()
                                    ?: (source as? BuiltInRtlSource)?.diagnostics().orEmpty(),
                            iqCallbackRejected = s.acquisition.rejectedBlocks,
                            audioFeedCalls = s.audioFeedCalls,
                            audioFeedNanos = s.audioFeedNanos,
                            audioFeedMaxNanos = s.audioFeedMaxNanos,
                            audioFeedOver1ms = s.audioFeedOver1ms,
                            measuredMsps = rate,
                            stalls = stalls,
                            maxGapMs = maxGap / 1e6,
                            skippedFrames = s.skipped.get(),
                        )
                    }
            }
            val rspStartupEnd =
                rsp != null &&
                    !final &&
                    now - start >= 10_000_000_000L &&
                    s.rspStartupCheckpoint.get() == null
            if (final || rspStartupEnd || now >= nextLog) {
                val loggedRate =
                    if (final) samples.toDouble() / (now - start).coerceAtLeast(1) * 1000 else rate
                val rf =
                    "t=%.1fs n=%d rate=%.4fMS/s stalls=%d gapMax=%.1fms fftSkip=%d retunes=%d"
                        .format(
                            java.util.Locale.US,
                            (now - start) / 1e9,
                            samples,
                            loggedRate,
                            stalls,
                            maxGap / 1e6,
                            s.skipped.get(),
                            retunes,
                        )
                val label =
                    when {
                        final -> "RF END"
                        rspStartupEnd -> "RSP STARTUP END"
                        else -> "MIN"
                    }
                val audio = if (!final || rsp != null) " | ${s.audioSummary.get()}" else ""
                val summary = "$label #${s.id} $rf$audio"
                if (rspStartupEnd) {
                    val rdsState = rds.snapshot()
                    // Keep one checkpoint per session, outside the rolling log tail.
                    s.rspStartupCheckpoint.set(
                        buildString {
                            appendLine(summary)
                            appendLine(
                                "$label #${s.id} ${checkNotNull(rsp).diagnostics()}; flaggedBlocks=${acquisition.explicitDiscontinuities}"
                            )
                            wp1.summary(LongArray(16))?.let { appendLine("$label #${s.id} $it") }
                            appendLine(
                                "$label #${s.id} rdsEnabled=${rdsState.enabled} rdsOverflow=${rdsState.overflows}"
                            )
                        }
                    )
                } else {
                    log(summary)
                    if (rsp != null) {
                        log(
                            "RSP USB #${s.id} ${rsp.diagnostics()}; flaggedBlocks=${acquisition.explicitDiscontinuities}"
                        )
                        if (final) wp1.summary(LongArray(16))?.let { log("$label #${s.id} $it") }
                    }
                    nextLog = now + 60_000_000_000L
                }
            }
            report = now
            previousSamples = samples
        }
        try {
            dmr.prepareSavedKey(s.centerHz.get() + channelOffset)
            if (!s.audioReady.await(5, TimeUnit.SECONDS))
                error("Audio initialization timed out; stage=${s.audioStage.get()}")
            if (!s.alive.get()) return@thread
            mutable.update {
                if (session === s && s.alive.get()) it.copy(status = "Connecting IQ stream…")
                else it
            }
            if (aisRoute != null) log("AIS input=pool #${s.id}")
            if (dmrRoute != null) log("DMR input=pool #${s.id}")
            acarsRoute?.start()
            dmrRoute?.start()
            aisRoute?.start()
            rs41Route?.start()
            m17.start()
            if (!m17.awaitReady()) {
                m17.stop()
                log("M17 pool startup timed out")
            }
            ysf.start()
            if (!ysf.awaitReady()) {
                ysf.stop()
                log("YSF pool startup timed out")
            }
            dstar.start()
            if (!dstar.awaitReady()) {
                dstar.stop()
                log("DSTAR pool startup timed out")
            }
            balloonRoute.start()
            if (!balloonRoute.awaitReady()) balloonRoute.stop()
            ismRoute?.start()
            adsbRoute?.start()
            if (adsbRoute != null && !adsbRoute.awaitReady()) {
                adsbRoute.stop()
                adsb.host.gap(rdsSource, "ADS-B pool startup timed out")
                log("ADS-B pool startup timed out")
            }
            if (ismRoute != null && !ismRoute.awaitReady()) {
                ismRoute.stop()
                ism.host.gap(rdsSource, "ISM pool startup timed out")
                log("ISM pool startup timed out")
            }
            if (rs41Route != null && !rs41Route.awaitReady()) {
                rs41Route.stop()
                rs41.host.gap(rdsSource, "RS41 pool startup timed out")
                log("RS41 pool startup timed out")
            }
            if (aisRoute != null && !aisRoute.awaitReady()) {
                aisRoute.stop()
                ais.host.gap(rdsSource, "AIS pool startup timed out")
                log("AIS pool startup timed out")
            }
            if (dmrRoute != null && !dmrRoute.awaitReady()) {
                dmrRoute.stop()
                dmr.host.failPool(rdsSource, "Pool startup timed out")
                log("DMR pool: startup timed out")
            }
            if (acarsRoute != null && !acarsRoute.awaitReady()) {
                acarsRoute.stop()
                log("ACARS pool: startup timed out")
            }
            s.acquisition.stream(
                object : AcquisitionSession.Listener {
                    override fun onReady(description: String) {
                        start = System.nanoTime()
                        if (measured != null)
                            readyCheck = checkPoint(start, android.os.Process.getElapsedCpuTime())
                        last = start
                        report = start
                        nextLog = start + 60_000_000_000L
                        synchronized(this@startReceiverStream) {
                            if (session === s && s.alive.get())
                                mutable.update {
                                    it.copy(
                                        status = description,
                                        usbInputDiagnostics =
                                            rsp?.diagnostics()
                                                ?: (source as? BuiltInRtlSource)
                                                    ?.diagnostics()
                                                    .orEmpty(),
                                        connections = it.connections + 1,
                                        sourceCapabilities = source.capabilities,
                                        rfSampleRates =
                                            source.capabilities.sampleRatesAt(
                                                it.config.frequencyHz
                                            ),
                                        programmedControls = rsp?.programmedControls().orEmpty(),
                                        rfControlStatus = rsp?.rfControlStatus(),
                                        rfControls = source.capabilities.controls(it.config),
                                        digitalAgcOffRequested = source.digitalAgcOffRequested,
                                    )
                                }
                        }
                        if (replay == null) {
                            s.settleUntil = System.nanoTime() + 400_000_000
                            s.discardRemaining = config.sampleRate * 400L / 1000
                        }
                        log("READY $description")
                    }

                    override fun onBlock(block: BorrowedIqBlock) {
                        if (!s.alive.get()) return
                        val rfStatus = rsp?.rfControlStatus()
                        if (mutable.value.rfControlStatus != rfStatus) {
                            mutable.update { it.copy(rfControlStatus = rfStatus) }
                        }
                        val iqBytes = block.bytes
                        val count = block.byteCount
                        val complexCount = block.complexCount
                        block.recordedCenterHz
                            ?.takeIf { it != s.centerHz.get() }
                            ?.let { center ->
                                s.targetTuningRevision.incrementAndGet()
                                s.centerHz.set(center)
                                textMonitor.endSession(s.id)
                                RadioService.signalId.invalidate(s, "Recorded RF center changed.")
                                channelOffset = 0
                                mutable.update {
                                    it.copy(
                                        config = it.config.copy(frequencyHz = center),
                                        channelOffsetHz = 0,
                                    )
                                }
                            }
                        if (block.discontinuity != null) {
                            advanceTargetGap(
                                s.displayEpoch,
                                s.targetReplaySeek,
                                replay != null,
                                requireNotNull(block.discontinuity),
                            )
                            val reason = "Source gap: ${block.discontinuity}"
                            dmr.autoRecorder?.boundary(reason, true)
                            s.capture.get()?.sourceGap(reason)
                            finishAudioRecording(reason)
                            rds.invalidateSource(rdsSource, reason)
                            packets.host.invalidate(reason)
                            acars.host.invalidate(reason)
                            if (acarsRoute == null) acars.iq.host.invalidate(reason)
                            if (aisRoute == null) ais.host.invalidate(reason)
                            if (dmrRoute == null) dmr.host.invalidate(reason)
                            waterfall.separator()
                        }
                        val acarsTicket = acars.host.ticket()
                        val requested =
                            synchronized(this@startReceiverStream) {
                                val hz =
                                    if (System.nanoTime() >= s.nextTuneAt)
                                        s.requestedCenter.getAndSet(0)
                                    else 0L
                                if (hz != 0L) {
                                    s.capture
                                        .get()
                                        ?.boundary("hardware retuned before capture completed")
                                    if (rsp != null) rds.invalidateSource(rdsSource, "RSP retuned")
                                    s.centerHz.set(hz)
                                    channelOffset = 0
                                    s.displayEpoch.incrementAndGet()
                                    waterfall.separator()
                                    mutable.update {
                                        it.copy(
                                            config = it.config.copy(frequencyHz = hz),
                                            rfControls =
                                                source.capabilities.controls(
                                                    it.config.copy(frequencyHz = hz)
                                                ),
                                            rfSampleRates = source.capabilities.sampleRatesAt(hz),
                                            channelOffsetHz = 0,
                                            waterfallVersion = waterfall.version,
                                            bins = FloatArray(2048) { -120f },
                                            spectrumBins = FloatArray(2048) { -120f },
                                        )
                                    }
                                }
                                hz
                            }
                        if (requested != 0L) {
                            s.acquisition.tune(requested)
                            if (rsp != null) {
                                val applied = rsp.programmedControls()
                                val priorControls = mutable.value.programmedControls
                                val lna = applied[RspSource.LNA_CONTROL]
                                val oldLna = priorControls[RspSource.LNA_CONTROL]
                                if (oldLna != null && lna != oldLna) {
                                    val message =
                                        "LNA adjusted from $oldLna to $lna for this frequency"
                                    log(message)
                                    mutable.update {
                                        it.copy(programmedControls = applied, status = message)
                                    }
                                } else mutable.update { it.copy(programmedControls = applied) }
                            }
                            s.nextTuneAt = System.nanoTime() + 120_000_000
                            s.settleUntil = System.nanoTime() + 400_000_000
                            s.discardRemaining = config.sampleRate * 400L / 1000
                            retunes++ // Aggregate in minute/final summaries; never log each
                            // drag step.
                        }
                        val gainChange = s.requestedGain.getAndSet(null)
                        if (gainChange != null) {
                            dmr.autoRecorder?.boundary("RF gain changed")
                            val rspGains = gainChange.rspGains
                            if (rspGains != null) {
                                val sourceBefore = checkNotNull(rsp).programmedControls()
                                rsp.setRfGains(rspGains)
                                if (sourceBefore != rsp.programmedControls()) {
                                    mutable.update {
                                        it.copy(programmedControls = rsp.programmedControls())
                                    }
                                    s.displayEpoch.incrementAndGet()
                                    waterfall.separator()
                                    // The current callback contains pre-restart IQ.
                                    return
                                }
                            } else {
                                s.acquisition.setGain(gainChange.index)
                                synchronized(this@startReceiverStream) {
                                    s.capture
                                        .get()
                                        ?.boundary("RF gain changed before capture completed")
                                    s.displayEpoch.incrementAndGet()
                                    waterfall.separator()
                                    mutable.update {
                                        it.copy(
                                            config = it.config.copy(gainIndex = gainChange.index),
                                            waterfallVersion = waterfall.version,
                                        )
                                    }
                                }
                                s.settleUntil = System.nanoTime() + 400_000_000
                                s.discardRemaining = config.sampleRate * 400L / 1000
                                log(
                                    "RF GAIN ${gainChange.index?.let {"index=$it"} ?: "tuner auto"}; RTL AGC off requested=${source.digitalAgcOffRequested}"
                                )
                            }
                        }
                        val now = System.nanoTime()
                        val gap = now - last
                        last = now
                        maxGap = maxOf(maxGap, gap)
                        if (gap > 250_000_000) stalls++
                        samples += complexCount
                        if (now < s.settleUntil || s.discardRemaining > 0) {
                            s.discardRemaining =
                                (s.discardRemaining - complexCount).coerceAtLeast(0)
                            return
                        }
                        if (
                            !simulated &&
                                replay == null &&
                                dmr.host.isEnabled() &&
                                !mutable.value.capturing &&
                                s.requestedCenter.get() == 0L &&
                                s.requestedGain.get() == null &&
                                count > 0
                        ) {
                            dmr.autoRecorder?.offer(
                                block,
                                dev.carpathian.sdr.core.decoders.voice.VoiceSource(
                                    dev.carpathian.sdr.core.decoders.IqClock(
                                        rdsSource,
                                        rdsSource,
                                        config.sampleRate,
                                        s.centerHz.get(),
                                    ),
                                    s.centerHz.get() + channelOffset,
                                ),
                                config.copy(frequencyHz = s.centerHz.get()),
                                receiverSettings,
                                source.capabilities.name,
                            )
                        }

                        if (s.requestedCenter.get() == 0L && s.requestedGain.get() == null) {
                            s.capture.get()?.offer(block, s.centerHz.get())
                            val started = System.nanoTime()
                            wp1.push(
                                block,
                                Math.toIntExact(s.displayEpoch.get()),
                                s.centerHz.get(),
                                receiverSettings,
                                channelOffset,
                                acarsTicket,
                                packets.host.ticket(),
                                rds.ticket(),
                                continuousOffset?.takeIf { it.offset == channelOffset }?.token ?: 0,
                            )
                            val elapsed = System.nanoTime() - started
                            s.audioFeedCalls++
                            s.audioFeedNanos += elapsed
                            s.audioFeedMaxNanos = maxOf(s.audioFeedMaxNanos, elapsed)
                            if (elapsed > 1_000_000) s.audioFeedOver1ms++
                        }
                        if (now - report >= 1_000_000_000) report(now)
                    }
                }
            )
            if (replay != null && s.alive.get()) {
                val fence = wp1.eofFence()
                s.vfoPool?.requestEnd(fence)
                naturalIqEnd = true
                RadioService.signalId.end(s, fence, true)
                m17.finish(fence)
                ysf.finish(fence)
                dstar.finish(fence)
                balloonRoute.finish(fence)
                if (aisRoute?.finish(fence) != true) ais.host.endSource(rdsSource, true)
                if (adsbRoute?.finish(fence) != true) adsb.host.endSource(rdsSource, true)
                if (rs41Route?.finish(fence) != true) rs41.host.endSource(rdsSource, true)
                if (ismRoute?.finish(fence) != true) ism.host.endSource(rdsSource, true)
                if (dmrRoute == null) dmr.host.endSource(rdsSource, true)
                else dmrRoute.finish(fence)
                val acarsEnded = acarsRoute?.finish(fence) ?: false
                if (!acarsEnded) acars.iq.host.endSource(rdsSource, true)
                s.inputEnded.set(true)
                s.vfoPool?.signalControl()
                s.decoderFinished.await(2, TimeUnit.SECONDS)
                val deadline = System.nanoTime() + 2_000_000_000
                while (s.alive.get() && s.pcmQueued.get() > 2 && System.nanoTime() < deadline) {
                    LockSupport.parkNanos(10_000_000)
                }
                synchronized(this) {
                    if (session === s && s.alive.get())
                        mutable.update { it.copy(status = "Replay complete") }
                }
            }
        } catch (e: Exception) {
            streamFailed = true
            if (s.alive.get()) fail(s, "Stream ended: ${e.message ?: e.javaClass.simpleName}")
        } finally {
            try {
                if (!naturalIqEnd) RadioService.signalId.end(s, null, false)
                endWall = System.nanoTime()
                endCpu = android.os.Process.getElapsedCpuTime()
                report(endWall, true)
                if (!naturalIqEnd) {
                    ais.host.endSource(rdsSource, false)
                    adsb.host.endSource(rdsSource, false)
                    rs41.host.endSource(rdsSource, false)
                    ism.host.endSource(rdsSource, false)
                    dmr.host.endSource(rdsSource, false)
                }
                s.alive.set(false)
                s.acquisition.close()
                dmr.autoRecorder?.boundary("Source ended")
                s.capture.get()?.cancel("source ended before capture completed")
                synchronized(this) {
                    if (session === s) {
                        rds.endSource(rdsSource)
                        mutable.update {
                            it.copy(
                                running = false,
                                status = it.status,
                                sourceCapabilities = source.capabilities,
                                usbInputDiagnostics =
                                    rsp?.diagnostics()
                                        ?: (source as? BuiltInRtlSource)?.diagnostics().orEmpty(),
                            )
                        }
                    }
                }
            } finally {
                try {
                    s.alive.set(false)
                    try {
                        s.acquisition.close()
                    } finally {
                        aisRoute?.stop()
                        aisRoute?.awaitClosed()
                        aisRoute?.summary?.let { log("$it #${s.id}") }
                        m17.stop()
                        m17.awaitClosed()
                        if (M17Runtime.wake === m17Wake) M17Runtime.wake = null
                        ysf.stop()
                        ysf.awaitClosed()
                        if (YsfRuntime.wake === ysfWake) YsfRuntime.wake = null
                        dstar.stop()
                        dstar.awaitClosed()
                        if (DstarRuntime.wake === dstarWake) DstarRuntime.wake = null
                        balloonRoute.stop()
                        balloonRoute.awaitClosed()
                        BalloonRuntime.host.signalRoute = null
                        rs41Route?.stop()
                        rs41Route?.awaitClosed()
                        rs41Route?.summary?.let { log("$it #${s.id}") }
                        if (rs41.signalRoute === rs41Signal) rs41.signalRoute = null
                        ismRoute?.stop()
                        ismRoute?.awaitClosed()
                        ismRoute?.summary?.let { log("$it #${s.id}") }
                        if (ism.signalRoute === ismSignal) ism.signalRoute = null
                        adsbRoute?.stop()
                        adsbRoute?.awaitClosed()
                        adsbRoute?.summary?.let { log("$it #${s.id}") }
                        if (adsb.signalRoute === adsbSignal) adsb.signalRoute = null
                        acarsRoute?.stop()
                        acarsRoute?.awaitClosed()
                        if (!naturalIqEnd) dmrRoute?.stop()
                        dmrRoute?.awaitClosed()
                        dmrRoute?.let { log("${it.summary} #${s.id}") }
                        wp1.readers.await()
                        try {
                            if (measured != null)
                                log(
                                    rateCheckLine(
                                        source.capabilities.name,
                                        config.sampleRate,
                                        readyCheck,
                                        checkPoint(endWall, endCpu),
                                        streamFailed,
                                    )
                                )
                        } finally {
                            Wp1Native.close(wp1.handle)
                        }
                    }
                } finally {
                    acquisitionWorkers.decrementAndGet()
                }
            }
        }
    }
}
