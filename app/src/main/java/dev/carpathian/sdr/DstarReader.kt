package dev.carpathian.sdr

import dev.carpathian.sdr.core.RecordedIqSource
import dev.carpathian.sdr.core.decoders.*

internal object DstarPoolNative {
    init {
        System.loadLibrary("sdr_dsp")
    }

    external fun attach(pool: Long, rate: Int, center: Long, offset: Int, queue: Int): Long

    external fun read(
        handle: Long,
        header: ByteArray,
        chunk: ByteArray,
        bits: ByteArray,
        timing: LongArray,
    ): Int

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

internal data class DstarSelection(val ticket: Long, val center: Long, val offset: Int)

internal class DstarReader(
    pool: Long,
    private val source: String,
    private val plan: DstarSelection,
    private val rate: Int,
    queue: Int,
    private val replay: RecordedIqSource?,
    private val targets: ReceivedTargetRepository,
    private val log: (String) -> Unit,
) : PoolRoute.Reader {
    private val handle = DstarPoolNative.attach(pool, rate, plan.center, plan.offset, queue)
    override val waitSignal = DstarPoolNative.waitSignal(handle)
    private val header = ByteArray(41)
    private val slow = ByteArray(3)
    private val bits = ByteArray(11)
    private val timing = LongArray(10)
    private val stats = LongArray(3)
    private val losses = LongArray(3)
    private val data = DstarSlowData()
    private val speech = DstarSpeech()
    private var kind = 0
    private var epoch = -1L
    private var liveAnchorSample = 0L
    private var liveAnchorMillis = 0L
    private var clock: IqClock? = null
    private var latest: DstarObservation? = null
    private var eofSample: Long? = null
    private var sealed = false
    private var summary = ""

    init {
        DstarRuntime.bind(this, plan.ticket)
    }

    override fun read(): PoolRoute.Stamp? {
        kind = DstarPoolNative.read(handle, header, slow, bits, timing)
        return if (kind == 0) null else PoolRoute.Stamp(timing[0], timing[1].toInt(), timing[2])
    }

    override fun deliver(stamp: PoolRoute.Stamp, current: () -> Boolean) {
        if (!current()) return
        val sample = timing[3]
        val fraction = timing[4].toInt()
        if (epoch != stamp.epoch) {
            epoch = stamp.epoch
            clock =
                IqClock(
                    source,
                    "$source-${stamp.generation}-$epoch",
                    rate,
                    plan.center,
                    replay?.sampleZeroUtcAt(sample),
                )
            liveAnchorSample = sample
            if (replay == null) liveAnchorMillis = System.currentTimeMillis()
        }
        val src = checkNotNull(clock)
        val wall =
            src.utcMillis(sample)
                ?: if (replay == null) liveAnchorMillis + (sample - liveAnchorSample) * 1000 / rate
                else null
        if (timing[5] != 0L) {
            val id = DstarHeader.fromVerified(header)
            if (kind == 1 || latest?.header != id) {
                speech.end()
                data.reset()
                val at =
                    DstarObservation(src, plan.center + plan.offset, sample, fraction, wall, id)
                DstarRuntime.start(this, at, kind != 1, current)
                latest = at
            }
        }
        val at = latest?.copy(sample = sample, fraction = fraction, wall = wall)
        when (kind) {
            2,
            6 -> {
                if (at == null) {
                    DstarRuntime.syncOnly(this, current, false)
                    return
                }
                latest = at
                val erased = kind == 6
                if (erased) data.discard()
                else
                    data.accept(
                        timing[6].toInt(),
                        slow,
                        at.header.my,
                        { DstarRuntime.text(this, at, it, current) },
                        { DstarRuntime.position(this, at, it, targets, current) },
                    )
                if (!current()) return
                val decoded = speech.decode(bits, timing[7].toInt(), timing[8].toInt(), erased)
                val guard =
                    decoded?.generation?.let { rev -> { ExternalVoiceCodec.generation == rev } }
                DstarRuntime.frame(
                    this,
                    at,
                    decoded?.pcm,
                    erased || decoded?.outcome == 1 || decoded?.outcome == 2,
                    guard,
                    current,
                )
            }
            3,
            4 -> {
                DstarRuntime.end(
                    this,
                    at,
                    if (kind == 3) "End of transmission" else "Lost sync",
                    kind == 4,
                    current,
                )
                clear()
            }
            5 -> {
                DstarRuntime.syncOnly(this, current, true)
            }
        }
    }

    private fun clear() {
        latest = null
        data.reset()
        speech.end()
    }

    override fun gap() {
        DstarRuntime.gap(this)
        clear()
    }

    override fun current(epoch: Long) = DstarPoolNative.current(handle, epoch)

    override fun epoch() = DstarPoolNative.epoch(handle)

    override fun reached(fence: PoolRoute.Fence): Boolean {
        val reached = DstarPoolNative.reached(handle, fence.generation, fence.through)
        if (reached) eofSample = fence.through
        return reached
    }

    override fun finish(current: (() -> Boolean)?): Boolean {
        sealed = current?.invoke() == true
        if (sealed) {
            val at =
                latest?.let { last ->
                    val sample = eofSample ?: last.sample
                    last.copy(
                        sample = sample,
                        fraction = 0,
                        wall =
                            last.clock.utcMillis(sample)
                                ?: last.wall?.plus((sample - last.sample) * 1000 / rate),
                    )
                }
            DstarRuntime.end(this, at, "End of recording", false, requireNotNull(current))
        }
        clear()
        return true
    }

    override fun snapshot(active: Boolean) {
        if (active && DstarPoolNative.stats(handle, stats)) {
            DstarPoolNative.loss(handle, losses)
            summary =
                "gapEvents=${losses[0]} unknownLoss=${losses[1]} ingressDroppedBlocks=${losses[2]} poolSkips=${stats[1]} outputDrops=${stats[0]}"
            DstarRuntime.loss(this, summary)
        }
    }

    override fun retire() {
        DstarPoolNative.retire(handle)
    }

    override fun detach(): Boolean {
        snapshot(true)
        return DstarPoolNative.detach(handle)
    }

    override fun release() {
        try {
            DstarRuntime.retire(this, !sealed)
            clear()
            log("D-STAR pool $summary")
        } finally {
            DstarPoolNative.release(handle)
        }
    }
}
