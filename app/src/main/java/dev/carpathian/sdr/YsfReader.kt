package dev.carpathian.sdr

import dev.carpathian.sdr.core.RecordedIqSource
import dev.carpathian.sdr.core.decoders.*

internal object YsfPoolNative {
    init {
        System.loadLibrary("sdr_dsp")
    }

    external fun attach(pool: Long, rate: Int, center: Long, offset: Int, queue: Int): Long

    external fun read(handle: Long, fields: ByteArray, payload: ByteArray, timing: LongArray): Int

    external fun current(handle: Long, epoch: Long): Boolean

    external fun epoch(handle: Long): Long

    external fun reached(handle: Long, generation: Int, through: Long): Boolean

    external fun stats(handle: Long, out: LongArray): Boolean

    external fun loss(handle: Long, out: LongArray)

    external fun detach(handle: Long): Boolean

    external fun retire(handle: Long): Boolean

    external fun release(handle: Long)

    external fun waitSignal(handle: Long): Long
}

internal data class YsfSelection(val ticket: Long, val center: Long, val offset: Int)

internal class YsfReader(
    pool: Long,
    private val source: String,
    private val plan: YsfSelection,
    private val rate: Int,
    queue: Int,
    private val replay: RecordedIqSource?,
    private val targets: ReceivedTargetRepository,
    private val log: (String) -> Unit,
) : PoolRoute.Reader {
    private val handle = YsfPoolNative.attach(pool, rate, plan.center, plan.offset, queue)
    override val waitSignal = YsfPoolNative.waitSignal(handle)
    private val wire = ByteArray(46)
    private val payload = ByteArray(90)
    private val timing = LongArray(6)
    private val stats = LongArray(3)
    private val losses = LongArray(3)
    private var eofSample: Long? = null
    private var kind = 0
    private var protocol = YsfProtocol(rate)
    private var codec = 0L
    private val externalSpeech = if (BuildConfig.DMR_VOICE_ENABLED) null else YsfExternalSpeech()
    private var sealed = false
    private var clock: IqClock? = null
    private var liveAnchorSample = 0L
    private var liveAnchorMillis = 0L
    private var epoch = -1L
    private var latest: YsfObservation? = null
    private var codecDt = -1
    private var summary = ""

    init {
        YsfRuntime.bind(this, plan.ticket)
    }

    override fun read(): PoolRoute.Stamp? {
        kind = YsfPoolNative.read(handle, wire, payload, timing)
        return if (kind == 0) null else PoolRoute.Stamp(timing[0], timing[1].toInt(), timing[2])
    }

    override fun deliver(stamp: PoolRoute.Stamp, current: () -> Boolean) {
        if (!current()) return
        if (epoch != stamp.epoch) {
            clock =
                IqClock(
                    source,
                    "$source-${stamp.generation}-${stamp.epoch}",
                    rate,
                    plan.center,
                    replay?.sampleZeroUtcAt(timing[3]),
                )
            liveAnchorSample = timing[3]
            if (replay == null) liveAnchorMillis = System.currentTimeMillis()
            epoch = stamp.epoch
        }
        val src = checkNotNull(clock)
        fun emit(event: YsfEvent) {
            if (!current()) return
            var pcm: ShortArray? = null
            var erased = 0
            var providerGeneration: Long? = null
            if (event is YsfEvent.Frame) {
                val f = event.fields
                latest =
                    YsfObservation(
                        src,
                        plan.center + plan.offset,
                        timing[3],
                        timing[4].toInt(),
                        src.utcMillis(timing[3])
                            ?: if (replay == null)
                                liveAnchorMillis + (timing[3] - liveAnchorSample) * 1000 / rate
                            else null,
                        event.identity,
                        f,
                    )
                if (BuildConfig.DMR_VOICE_ENABLED && f.fi == 1 && f.dt != 1) {
                    val family = if (f.dt == 3) 88 else 49
                    if (family != codecDt) {
                        closeCodec()
                        codecDt = family
                        codec = YsfSpeech.open()
                        check(codec != 0L)
                    }
                    pcm = ShortArray(160 * if (f.subheader) 2 else 5)
                    erased = YsfSpeech.decode(codec, f.dt, f.subheader, payload, pcm)
                } else if (f.fi == 1 && f.dt != 1) {
                    externalSpeech?.decode(f.dt, f.subheader, payload)?.let {
                        pcm = it.pcm
                        erased = it.erased
                        providerGeneration = it.generation
                    }
                }
            }
            val observed =
                if (event is YsfEvent.End) boundary(timing[3], timing[4].toInt()) else latest
            YsfRuntime.publish(
                this,
                event,
                observed,
                pcm,
                erased,
                targets,
                audioGuard =
                    providerGeneration?.let { revision ->
                        { ExternalVoiceCodec.generation == revision }
                    },
                current = current,
            )
            if (event is YsfEvent.End) {
                latest = null
                closeCodec()
            }
        }
        YsfRuntime.rejects(this, if (kind == 2) 1 else 0, timing[5].toInt(), current)
        if (kind == 1) protocol.accept(YsfFrame.fromNative(wire), timing[3], ::emit)
        else protocol.reject(::emit)
    }

    private fun boundary(sample: Long, fraction: Int): YsfObservation? =
        latest?.let { last ->
            val wall =
                last.clock.utcMillis(sample)
                    ?: last.wall?.plus((sample - last.sample) * 1000 / rate)
            last.copy(sample = sample, fraction = fraction, wall = wall)
        }

    private fun closeCodec() {
        if (codec != 0L) YsfSpeech.close(codec)
        codec = 0
        codecDt = -1
        externalSpeech?.end()
    }

    override fun gap() {
        YsfRuntime.gap(this)
        protocol = YsfProtocol(rate)
        latest = null
        closeCodec()
    }

    override fun current(epoch: Long) = YsfPoolNative.current(handle, epoch)

    override fun epoch() = YsfPoolNative.epoch(handle)

    override fun reached(fence: PoolRoute.Fence): Boolean {
        val reached = YsfPoolNative.reached(handle, fence.generation, fence.through)
        if (reached) eofSample = fence.through
        return reached
    }

    override fun finish(current: (() -> Boolean)?): Boolean {
        sealed = current?.invoke() == true
        if (sealed)
            protocol.end(false) {
                YsfRuntime.publish(
                    this,
                    it,
                    eofSample?.let { end -> boundary(end, 0) },
                    null,
                    0,
                    targets,
                    current = requireNotNull(current),
                )
            }
        return true
    }

    override fun snapshot(active: Boolean) {
        if (active && YsfPoolNative.stats(handle, stats)) {
            YsfPoolNative.loss(handle, losses)
            summary =
                "gapEvents=${losses[0]} unknownLoss=${losses[1]} ingressDroppedBlocks=${losses[2]} poolSkips=${stats[1]} outputDrops=${stats[0]}"
            YsfRuntime.loss(this, summary)
        }
    }

    override fun retire() {
        YsfPoolNative.retire(handle)
    }

    override fun detach(): Boolean {
        snapshot(true)
        return YsfPoolNative.detach(handle)
    }

    override fun release() {
        try {
            YsfRuntime.retire(this, !sealed)
            closeCodec()
            log("YSF pool $summary")
        } finally {
            YsfPoolNative.release(handle)
        }
    }
}
