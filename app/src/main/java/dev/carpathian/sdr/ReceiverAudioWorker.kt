package dev.carpathian.sdr

import java.util.concurrent.locks.LockSupport
import kotlin.concurrent.thread
import kotlinx.coroutines.flow.update

internal fun RadioController.startReceiverAudio(
    s: ReceiverSession,
    rdsSource: String,
    decoderToken: Long,
) {
    audioWorkers.incrementAndGet()
    thread(name = "sdr-fm-audio") {
        val wp1 = s.wp1
        val pooled = Wp1AudioReader(wp1)
        var vfo: PoolRoute<Unit>? = null
        var handle = 0L
        var naturalEnd = false
        var lastRdsInput = System.nanoTime()
        var rdsTimedOut = false
        val readerStarted = System.nanoTime()
        var vfoIdleParks = 0L
        var appliedRoute = -1L
        fun maintainOutput(reopen: Boolean = false) {
            val route = audioRouteRevision.get()
            val restart = reopen || route != appliedRoute
            val enabled = !audioSuspended
            s.audioStage.set(if (restart) "opening/reopening output" else "maintaining output")
            val before = System.nanoTime()
            val ready = NativeAudio.updateOutput(handle, enabled, restart)
            val elapsed = (System.nanoTime() - before) / 1_000_000
            if (restart || elapsed >= 100)
                log(
                    "AUDIO output #${s.id} ready=$ready enabled=$enabled reopen=$restart elapsed=${elapsed}ms route=$route"
                )
            appliedRoute = route
            synchronized(this) {
                if (session === s)
                    mutable.update {
                        val suspended = audioSuspended
                        val recovering = !ready && !suspended
                        if (it.audioSuspended == suspended && it.audioRecovering == recovering) it
                        else it.copy(audioSuspended = suspended, audioRecovering = recovering)
                    }
            }
        }
        fun audioStats(final: Boolean = false) {
            val values = NativeAudio.stats(handle)
            val wakesPerSecond =
                vfoIdleParks * 1e9 / (System.nanoTime() - readerStarted).coerceAtLeast(1)
            s.wp1Summary.set(
                pooled.summary()?.let { summary ->
                    val levels =
                        if (s.source is RspSource) {
                            val peak =
                                pooled.playbackPeakDbfs()?.let { dbfs ->
                                    "%.1f".format(java.util.Locale.US, dbfs)
                                } ?: "n/a"
                            " fmChannelDbfs=${pooled.levelDbfs} fmPcmPeakDbfs=$peak"
                        } else ""
                    "$summary vfoIdlePollWakes/s=${"%.1f".format(java.util.Locale.US, wakesPerSecond)} ${vfo?.waitSummary().orEmpty()}$levels"
                }
            )
            s.skipped.set(pooled.spectrumSkipped)
            synchronized(this) {
                if (session === s)
                    mutable.update {
                        it.copy(
                            audioQueuedMs = values[0] / 64.0,
                            audioUnderruns = values[1],
                            audioOverruns = values[2],
                            audioClockPpm = values[3],
                            audioStatus =
                                if (audioSuspended) "Audio output paused"
                                else if (it.audioRecovering) "Audio output reconnecting…"
                                else if (DstarRuntime.state.value.enabled)
                                    if (
                                        BuildConfig.DMR_VOICE_ENABLED ||
                                            ExternalVoiceCodec.apiVersion >= 2
                                    )
                                        "AAudio · D-STAR speech"
                                    else "D-STAR · call and slow data"
                                else if (YsfRuntime.state.value.enabled)
                                    if (
                                        BuildConfig.DMR_VOICE_ENABLED ||
                                            ExternalVoiceCodec.available
                                    )
                                        "AAudio · YSF speech"
                                    else "YSF · data and call metadata"
                                else if (M17Runtime.state.value.enabled) "AAudio · M17 speech"
                                else if (dmr.host.isEnabled()) {
                                    if (
                                        BuildConfig.DMR_VOICE_ENABLED ||
                                            ExternalVoiceCodec.available
                                    )
                                        "AAudio · DMR speech"
                                    else "DMR · data and call metadata"
                                } else "AAudio · ${values[4]} Hz · ${receiverSettings.mode} mono",
                            audioXruns = values[5],
                            audioIqDropped = pooled.ingressDroppedComplex,
                            channelDbfs = pooled.levelDbfs,
                            squelchOpen = pooled.squelchOpen,
                        )
                    }
            }
            val summary =
                "pcm=%.0fms starve=%d pcmDrop=%d ppm=%d xrun=%d dip=%d gap=%d poolIngressDrop=%d"
                    .format(
                        java.util.Locale.US,
                        values[0] / 64.0,
                        values[1],
                        values[2],
                        values[3],
                        values[5],
                        values[6],
                        values[7],
                        pooled.ingressDroppedComplex,
                    )
            s.audioSummary.set("${receiverSettings.mode} $summary")
            if (final) log("AUDIO END #${s.id} $summary")
        }
        try {
            val startup = System.nanoTime()
            s.audioStage.set("allocating DSP")
            handle = NativeAudio.createWp1Pcm()
            val initialReceiver = receiverSettings
            // Open exactly once, including focus/route state, before RF can fill the queue.
            // create() allocates DSP only; it must not open a throwaway AAudio stream.
            maintainOutput()
            val outputRate = NativeAudio.stats(handle)[4]
            synchronized(this) {
                if (session === s && s.alive.get())
                    mutable.update {
                        it.copy(audioStatus = "AAudio · $outputRate Hz · pooled mono")
                    }
            }
            log(
                "AUDIO initialized #${s.id} output_hz=$outputRate mode=${initialReceiver.mode} mono elapsed=${(System.nanoTime()-startup)/1_000_000}ms"
            )
            val route = vfoPoolRoute(s, pooled, handle, rdsSource, decoderToken)
            vfo = route
            route.startOnOwner()
            route.poll() // Bind before acquisition can publish or reach EOF.
            s.vfoPool = route
            s.audioReady.countDown()
            val voiceClock = dev.carpathian.sdr.core.decoders.voice.VoicePlaybackClock()
            var nextReport = System.nanoTime() + 1_000_000_000
            while (s.alive.get()) {
                maintainOutput()
                pooled.flushOnSourceBoundary(s, handle)
                if (System.nanoTime() >= nextReport) {
                    audioStats()
                    pooled.checkCallbacks()
                    nextReport = System.nanoTime() + 1_000_000_000
                }
                // Leave headroom for a whole decoded block; do not turn a TCP
                // catch-up burst into dropped PCM. Wait only on this worker.
                val deadline = System.nanoTime() + 500_000_000
                while (s.alive.get() && NativeAudio.queuedPcm(handle) > 8192) {
                    maintainOutput()
                    if (System.nanoTime() >= deadline) {
                        // An output can stall without delivering its disconnect callback.
                        // Reset playback only; acquisition, DSP and decoder clocks continue.
                        maintainOutput(reopen = true)
                        break
                    }
                    LockSupport.parkNanos(2_000_000)
                }
                if (!s.alive.get()) break
                s.pcmQueued.set(NativeAudio.queuedPcm(handle))
                s.audioStage.set("waiting for IQ")
                val voiceState = dmr.host.control()
                val voiceGain = if (muted || scanMuted) 0f else volume
                val digitalVoice =
                    DstarRuntime.feed(handle, voiceGain) ||
                        YsfRuntime.feed(handle, voiceGain) ||
                        M17Runtime.feed(handle, voiceGain)
                if (!digitalVoice)
                    NativeAudio.voiceMode(handle, voiceState.enabled, voiceState.audioEpoch)
                val dmrSpeech =
                    (BuildConfig.DMR_VOICE_ENABLED || ExternalVoiceCodec.available) &&
                        voiceState.enabled
                if (!digitalVoice && dmrSpeech && NativeAudio.queuedPcm(handle) < 5120) {
                    val speech =
                        voiceClock.next(voiceState.audioEpoch, System.nanoTime()) {
                            dmr.host.pollAudio()
                        }
                    if (speech != null)
                        dmr.host.deliver(speech) { frame ->
                            NativeAudio.pushVoice(
                                handle,
                                frame.copyPcm(),
                                if (muted || scanMuted) 0f else volume,
                                speech.epoch,
                            )
                        }
                }
                s.audioStage.set("waiting for WP1 PCM")
                val sequence = route.outputSequence()
                val mpxDrained = drainVfoMpx(s, pooled, rdsSource)
                if (route.poll() || mpxDrained) {
                    lastRdsInput = System.nanoTime()
                    rdsTimedOut = false
                    continue
                }
                if (!s.inputEnded.get() || !route.isClosed) {
                    val timeoutMs = if (dmrSpeech || digitalVoice) 10 else 50
                    if (!route.awaitOutput(sequence, timeoutMs)) {
                        // A closed reader can briefly precede acquisition EOF.
                        LockSupport.parkNanos(timeoutMs * 1_000_000L)
                        if (!route.isClosed) ++vfoIdleParks
                    }
                    continue
                }
                if (!rdsTimedOut && System.nanoTime() - lastRdsInput > 1_000_000_000L) {
                    rds.invalidateSource(rdsSource, "Waiting for source")
                    rdsTimedOut = true
                }
                if (M17Runtime.hasAudio() || YsfRuntime.hasAudio() || DstarRuntime.hasAudio()) {
                    if (NativeAudio.queuedPcm(handle) >= 5120) LockSupport.parkNanos(2_000_000)
                    continue
                }
                val voiceEnd = dmr.host.control()
                if (
                    voiceEnd.enabled &&
                        voiceEnd.failure == null &&
                        (!voiceEnd.finished || dmr.host.hasAudio() || voiceClock.hasPending())
                )
                    continue
                val drainDeadline = System.nanoTime() + 2_000_000_000L
                while (
                    s.alive.get() &&
                        NativeAudio.queuedPcm(handle) > 2 &&
                        System.nanoTime() < drainDeadline
                ) LockSupport.parkNanos(2_000_000)
                s.pcmQueued.set(0)
                naturalEnd = s.alive.get()
                break
            }
        } catch (e: Throwable) {
            fail(s, "Audio: ${e.message ?: e.javaClass.simpleName}")
        } finally {
            try {
                textMonitor.endSession(s.id, drain = naturalEnd)
                vfo?.closeOnOwner()
                synchronized(this) { if (session === s) finishAudioRecording("Audio source ended") }
                rds.endSource(rdsSource)
                packets.host.endSource(rdsSource, naturalEnd)
                acars.host.endSource(rdsSource, naturalEnd)
                if (s.acarsPool == null || !naturalEnd)
                    acars.iq.host.endSource(rdsSource, naturalEnd)
                if (naturalEnd) decoders.finish(decoderToken)
                else decoders.cancelSource(decoderToken)
            } finally {
                s.decoderFinished.countDown()
                s.audioReady.countDown()
                try {
                    if (handle != 0L) {
                        try {
                            audioStats(true)
                        } finally {
                            NativeAudio.destroy(handle)
                        }
                    }
                    synchronized(this) {
                        if (session === s) mutable.update { it.copy(audioStatus = "Audio stopped") }
                    }
                    log("AUDIO closed")
                } finally {
                    audioWorkers.decrementAndGet()
                    wp1.readers.countDown()
                }
            }
        }
    }
}
