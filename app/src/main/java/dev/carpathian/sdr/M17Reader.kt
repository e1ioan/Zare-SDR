package dev.carpathian.sdr

import dev.carpathian.sdr.core.*
import dev.carpathian.sdr.core.decoders.*

internal object M17PoolNative {
    init {
        System.loadLibrary("sdr_dsp")
    }

    external fun attach(pool: Long, rate: Int, center: Long, offset: Int, queue: Int): Long

    external fun read(handle: Long, bytes: ByteArray, timing: LongArray): Int

    external fun current(handle: Long, epoch: Long): Boolean

    external fun epoch(handle: Long): Long

    external fun reached(handle: Long, generation: Int, through: Long): Boolean

    external fun stats(handle: Long, out: LongArray): Boolean

    external fun detach(handle: Long): Boolean

    external fun retire(handle: Long): Boolean

    external fun release(handle: Long)

    external fun waitSignal(handle: Long): Long
}

private val M17Link.protectedStream get() = stream && encrypted

internal data class M17Selection(val ticket: Long, val center: Long, val offset: Int)

internal class M17Reader(
    pool: Long,
    private val source: String,
    private val plan: M17Selection,
    rate: Int,
    queue: Int,
    private val replay: RecordedIqSource?,
    private val targets: ReceivedTargetRepository,
    private val log: (String) -> Unit,
    private val observeProtected: ((Long) -> Unit)? = null,
) : PoolRoute.Reader {
    private val handle = M17PoolNative.attach(pool, rate, plan.center, plan.offset, queue)
    private val wire = ByteArray(30)
    private val timing = LongArray(6)
    private val stats = LongArray(3)
    private var kind = 0
    private val rateHz = rate
    private var protocol: M17Protocol
    private var codec = 0L
    private var link: M17Link? = null
    private var sealed = false
    private var clock: IqClock? = null
    private var lastEpoch = -1L
    override val waitSignal = M17PoolNative.waitSignal(handle)

    init {
        M17Runtime.bind(this, plan.ticket, source, plan.center + plan.offset)
        protocol = newProtocol()
    }

    private fun newProtocol() =
        M17Protocol(rateHz, M17Runtime.selectedProfile(this)) { profile, lsf, fn, payload ->
            M17Runtime.openPayload(this, plan.ticket, profile, lsf, fn, payload)
        }

    override fun read(): PoolRoute.Stamp? {
        kind = M17PoolNative.read(handle, wire, timing)
        return if (kind == 0) null else PoolRoute.Stamp(timing[0], timing[1].toInt(), timing[2])
    }

    override fun deliver(stamp: PoolRoute.Stamp, current: () -> Boolean) {
        if (!current()) return
        if (lastEpoch != stamp.epoch) {
            clock =
                IqClock(
                    source,
                    "$source-${stamp.generation}-${stamp.epoch}",
                    rateHz,
                    plan.center,
                    replay?.sampleZeroUtcAt(timing[3]),
                )
            lastEpoch = stamp.epoch
        }
        var protected = false
        protocol.accept(kind, timing[5] != 0L, wire, timing[3]) { event ->
            if (!current()) return@accept
            if (event is M17Event.Link) link = event.link
            val src = checkNotNull(clock)
            val at =
                link?.let {
                    M17Observation(
                        src,
                        plan.center + plan.offset,
                        timing[3],
                        timing[4].toInt(),
                        src.utcMillis(timing[3])
                            ?: if (replay == null) System.currentTimeMillis() else null,
                        it,
                    )
                }
            if (at?.link?.protectedStream == true && event !is M17Event.End) protected = true
            val pcm =
                if (event is M17Event.Voice) {
                    if (codec == 0L)
                        codec =
                            M17Speech.open(event.mode3200).also {
                                check(it != 0L) { "Codec 2 initialization failed" }
                            }
                    ShortArray(320).also { M17Speech.decode(codec, event.bits, it) }
                } else null
            M17Runtime.publish(this, event, at, pcm, targets, current)
            if (event is M17Event.End) {
                link = null
                closeCodec()
            }
        }
        if (
            observeProtected != null &&
                timing[5] != 0L &&
                kind in 1..2 &&
                (protected || link?.protectedStream == true)
        ) {
            M17Runtime.recordProtected(this, plan.ticket, timing[3], current, observeProtected)
        }
    }

    private fun closeCodec() {
        if (codec != 0L) {
            M17Speech.close(codec)
            codec = 0
        }
    }

    override fun gap() {
        M17Runtime.invalidate(this)
        link = null
        closeCodec()
        protocol = newProtocol()
    }

    override fun current(epoch: Long) = M17PoolNative.current(handle, epoch)

    override fun epoch() = M17PoolNative.epoch(handle)

    override fun reached(fence: PoolRoute.Fence) =
        M17PoolNative.reached(handle, fence.generation, fence.through)

    override fun finish(current: (() -> Boolean)?): Boolean {
        sealed = current?.invoke() == true
        if (sealed)
            protocol.finish {
                M17Runtime.publish(this, it, null, null, targets, checkNotNull(current))
            }
        return true
    }

    override fun snapshot(active: Boolean) {
        if (active && M17PoolNative.stats(handle, stats)) {
            lastStats = "outputDrops=${stats[0]} poolSkips=${stats[1]} workerCpuNs=${stats[2]}"
        }
    }

    private var lastStats = "No worker sample"

    override fun retire() {
        M17PoolNative.retire(handle)
    }

    override fun detach(): Boolean {
        snapshot(true)
        return M17PoolNative.detach(handle)
    }

    override fun release() {
        try {
            M17Runtime.retire(this, !sealed)
            closeCodec()
            log("M17 pool $lastStats")
        } finally {
            M17PoolNative.release(handle)
        }
    }
}
