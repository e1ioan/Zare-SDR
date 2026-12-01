package dev.carpathian.sdr

import dev.carpathian.sdr.core.DemodMode
import dev.carpathian.sdr.core.RdsAvailability
import kotlin.math.abs
import kotlin.math.log10

/** One reader on the audio owner. Raw taps retain the existing 64 kHz decoder clock. */
internal class Wp1AudioReader(val stream: Wp1Stream) {
    val raw = FloatArray(1024)
    val playback = FloatArray(1024)
    val metadata = LongArray(5)
    val mpx = FloatArray(4096)
    val mpxMetadata = LongArray(3)
    private var mpxEpoch = -1L
    private var mpxRevision = -1L
    private var nextMpx = 0L
    private val rdsBatch = FloatArray(4096)
    private var rdsBatchSize = 0
    private var rdsBatchTicket = -1L
    private val stats = LongArray(16)
    val ingressDroppedComplex
        get() = stats[4]

    val spectrumSkipped
        get() = stats[8]

    var levelDbfs = -140f
        private set

    var squelchOpen = false
        private set

    private var playbackPeak = -1f
    private var lastPlaybackPeakDbfs: Float? = null

    fun notePlaybackPeak(count: Int) {
        for (i in 0 until count) playbackPeak = maxOf(playbackPeak, abs(playback[i]))
    }

    /** Peak at the PCM tap, before volume and playback clock conversion. */
    fun playbackPeakDbfs(): Float? {
        if (playbackPeak >= 0) {
            lastPlaybackPeakDbfs = 20 * log10(playbackPeak.coerceAtLeast(1e-8f))
            playbackPeak = -1f
        }
        return lastPlaybackPeakDbfs
    }

    var pcmIndex = 0L
        private set

    private var sourceGeneration = 0L
    private var epoch = -1L
    private var revision = -1L
    private var nextPcm = 0L
    private var pendingBoundary = false

    fun summary() = stream.summary(stats)

    fun checkCallbacks() = check(stats[14] == 0L) { "WP1 native consumer failed" }

    fun flushOnSourceBoundary(session: ReceiverSession, audio: Long) {
        val generation = session.displayEpoch.get()
        val pending = session.requestedCenter.get() != 0L || session.requestedGain.get() != null
        if ((pending && !pendingBoundary) || generation != sourceGeneration) {
            NativeAudio.flushWp1Pcm(audio)
            levelDbfs = -140f
            squelchOpen = false
        }
        pendingBoundary = pending
        sourceGeneration = generation
    }

    fun accept(count: Int) {
        val nextEpoch = metadata[0]
        val first = metadata[1]
        val nextRevision = metadata[2]
        if (nextEpoch == epoch && first > nextPcm) pcmIndex += first - nextPcm
        epoch = nextEpoch
        revision = nextRevision
        nextPcm = first + count
        levelDbfs = metadata[3] / 10f
        squelchOpen = metadata[4] != 0L
    }

    fun epochChanged(): Boolean = epoch >= 0 && metadata[0] != epoch

    fun revisionChanged(): Boolean = revision >= 0 && metadata[2] != revision

    fun acceptMpx(count: Int): Boolean {
        val epoch = mpxMetadata[0]
        val revision = mpxMetadata[1]
        val first = mpxMetadata[2]
        val gap =
            mpxEpoch >= 0 && mpxRevision == revision && (mpxEpoch != epoch || first != nextMpx)
        mpxEpoch = epoch
        mpxRevision = revision
        nextMpx = first + count
        return gap
    }

    fun offerMpx(rds: RdsCoordinator, source: String, ticket: Long, count: Int) {
        if (rdsBatchTicket != ticket) {
            rdsBatchSize = 0
            rdsBatchTicket = ticket
        }
        // Small hardware blocks share one decoder offer. Its eight-entry queue
        // then represents the same source time as on the legacy RTL route.
        var first = 0
        while (first < count) {
            val copied = minOf(count - first, rdsBatch.size - rdsBatchSize)
            mpx.copyInto(rdsBatch, rdsBatchSize, first, first + copied)
            first += copied
            rdsBatchSize += copied
            if (rdsBatchSize == rdsBatch.size) {
                rdsBatchSize = 0
                if (!rds.offer(source, ticket, rdsBatch, rdsBatch.size)) return
            }
        }
    }

    fun advance(count: Int) {
        pcmIndex += count
    }
}

internal fun RadioController.vfoPoolRoute(
    s: ReceiverSession,
    reader: Wp1AudioReader,
    audio: Long,
    source: String,
    decoderToken: Long,
): PoolRoute<Unit> {
    val wp1 = reader.stream
    val progress = LongArray(16)
    return PoolRoute(
        name = "VFO",
        selection = { Unit },
        attach = {
            object : PoolRoute.Reader {
                override val waitSignal = Wp1Native.waitSignal(wp1.handle)
                var readSettings: Wp1Stream.Settings? = null
                var count = 0
                var pendingGap = false

                override fun read(): PoolRoute.Stamp? {
                    val settings = wp1.settings ?: return null
                    count =
                        Wp1Native.readPcm(
                            wp1.handle,
                            settings.generation,
                            settings.revision,
                            reader.raw,
                            reader.playback,
                            reader.metadata,
                        )
                    if (count == 0 || reader.metadata[2] != settings.revision) return null
                    readSettings = settings
                    return PoolRoute.Stamp(
                        reader.metadata[0],
                        settings.generation,
                        settings.center,
                        settings.revision,
                        reader.metadata[1],
                        reader.metadata[1] + count,
                    )
                }

                override fun current(epoch: Long) = epoch == Wp1Native.epoch(wp1.handle, true)

                override fun epoch() = Wp1Native.epoch(wp1.handle, true)

                override fun reached(fence: PoolRoute.Fence) = wp1.vfoReached(progress)

                override fun gap() {
                    pendingGap = true
                }

                override fun deliver(stamp: PoolRoute.Stamp, current: () -> Boolean) {
                    val settings = checkNotNull(readSettings)
                    if (
                        deliverVfo(
                            s,
                            reader,
                            audio,
                            source,
                            decoderToken,
                            settings,
                            count,
                            pendingGap,
                            current,
                        )
                    )
                        pendingGap = false
                }
            }
        },
        currentInput = s::isPoolInputCurrent,
        onError = { fail(s, "VFO pool: $it") },
    )
}

/** MPX has its own drop boundary. A stalled RDS reader never holds the PCM ring. */
internal fun RadioController.drainVfoMpx(
    s: ReceiverSession,
    reader: Wp1AudioReader,
    source: String,
): Boolean {
    val wp1 = reader.stream
    var drained = false
    repeat(4) {
        val settings = wp1.settings ?: return drained
        val count =
            Wp1Native.readMpx(
                wp1.handle,
                settings.generation,
                settings.revision,
                reader.mpx,
                reader.mpxMetadata,
            )
        if (count == 0) return drained
        drained = true
        synchronized(this) {
            if (
                session === s &&
                    wp1.settings === settings &&
                    settings.receiver == receiverSettings &&
                    settings.offset == channelOffset &&
                    s.isPoolInputCurrent(settings.generation, settings.center) &&
                    reader.mpxMetadata[1] == settings.revision &&
                    reader.mpxMetadata[0] == Wp1Native.epoch(wp1.handle, true)
            ) {
                val gap = reader.acceptMpx(count)
                if (
                    rds.snapshot().enabled &&
                        RdsAvailability.accepts(
                            settings.center + settings.offset,
                            settings.receiver.mode,
                        ) &&
                        settings.rdsTicket == rds.ticket()
                ) {
                    if (gap) rds.invalidateSource(source, "Pooled MPX gap")
                    reader.offerMpx(
                        rds,
                        source,
                        if (gap) rds.ticket() else settings.rdsTicket,
                        count,
                    )
                }
            }
        }
    }
    return drained
}

private fun RadioController.deliverVfo(
    s: ReceiverSession,
    reader: Wp1AudioReader,
    audio: Long,
    source: String,
    decoderToken: Long,
    settings: Wp1Stream.Settings,
    count: Int,
    gap: Boolean,
    current: () -> Boolean,
): Boolean {
    synchronized(this) {
        val latest = reader.stream.settings
        val continuous =
            continuousOffset?.let { authorization ->
                settings.trackingToken == authorization.token &&
                    latest?.trackingToken == authorization.token &&
                    latest.revision == settings.revision &&
                    latest.generation == settings.generation &&
                    latest.center == settings.center &&
                    latest.receiver == settings.receiver
            } == true
        if (
            session !== s ||
                (!continuous && reader.stream.settings !== settings) ||
                (!continuous && settings.offset != channelOffset) ||
                settings.receiver != receiverSettings ||
                !current()
        )
            return false
        reader.flushOnSourceBoundary(s, audio)
        val revised = reader.revisionChanged()
        val epochChanged = reader.epochChanged()
        reader.accept(count)
        if (
            !gap &&
                !revised &&
                !epochChanged &&
                s.isPoolInputCurrent(settings.generation, settings.center) &&
                s.requestedGain.get() == null &&
                System.nanoTime() >= s.settleUntil
        )
            channelObservations.publish(
                s.id,
                settings,
                reader.metadata[0],
                reader.levelDbfs,
                reader.metadata[1] + count,
            )
        if (s.source is RspSource) reader.notePlaybackPeak(count)
        if (epochChanged || (gap && !revised)) NativeAudio.flushWp1Pcm(audio)
        if (gap && !revised) {
            finishAudioRecording("IQ or PCM discontinuity")
            acars.host.gap(source, "Pooled PCM boundary")
        }
        if (gap || revised) decoders.gap(decoderToken, "Pooled PCM boundary")

        if (settings.receiver.mode == DemodMode.NFM && textMonitor.ui.value.hz != null) {
            textMonitor.offer(
                s.id,
                settings.center + settings.offset,
                reader.metadata[0],
                settings.revision,
                reader.metadata[1],
                gap || revised || epochChanged,
                reader.raw,
                count,
            )
        }
        val rec = recording.get()
        if (
            rec != null &&
                rec.sessionId == s.id &&
                rec.settings == settings.receiver &&
                rec.center == settings.center
        )
            rec.capture.offer(reader.raw, count)
        decoders.offer(decoderToken, reader.raw, count, reader.pcmIndex, 64000)
        if (
            settings.receiver.mode == DemodMode.NFM &&
                packets.host.wants(source, settings.packetTicket)
        ) {
            if (gap && !revised) packets.host.gap(source, "Pooled PCM boundary")
            packets.host.offer(
                source,
                if (gap && !revised) packets.host.ticket() else settings.packetTicket,
                reader.raw,
                count,
                reader.pcmIndex,
                64000,
                settings.center,
                settings.offset.toLong(),
            )
        }
        if (
            acars.isPcm &&
                settings.receiver.mode == DemodMode.AM &&
                settings.receiver.amBandwidthHz == 10000 &&
                acars.host.wants(source, settings.acarsTicket)
        )
            acars.host.offer(
                source,
                settings.acarsTicket,
                reader.raw,
                count,
                reader.pcmIndex,
                64000,
                settings.center,
                settings.offset.toLong(),
            )
        reader.advance(count)
        // ReceiverAudioWorker selects the speaker provider before polling this route.
        // NativeAudio ignores analog playback while a speech provider owns the output.
        NativeAudio.pushWp1Pcm(
            audio,
            reader.playback,
            count,
            if (muted || scanMuted) 0f else volume,
        )
    }
    return true
}
