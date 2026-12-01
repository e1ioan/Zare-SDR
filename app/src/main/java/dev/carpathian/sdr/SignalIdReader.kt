package dev.carpathian.sdr

import dev.carpathian.sdr.core.ProcessingRates
import dev.carpathian.sdr.core.signalid.*

internal object SignalIdNative {
    init {
        System.loadLibrary("sdr_dsp")
    }

    external fun open(
        pool: Long,
        rate: Int,
        center: Long,
        target: Long,
        block: Int,
        queue: Int,
        span: Int,
        width: Int,
        flags: Int,
    ): Long

    external fun read(
        h: Long,
        timing: LongArray,
        iq: FloatArray,
        mag: DoubleArray,
        mpx: FloatArray,
        frame: ByteArray,
        remaining: Int,
    ): Int

    external fun ais(
        h: Long,
        a: BooleanArray,
        b: BooleanArray,
        offsets: IntArray,
        recovered: ByteArray,
        tail: Boolean,
    ): Int

    external fun extra(h: Long, records: LongArray, values: ShortArray, meta: IntArray): Int

    external fun box(h: Long, power: FloatArray, noise: FloatArray, info: DoubleArray): Int

    external fun noiseCalibration(h: Long, values: DoubleArray)

    external fun signal(h: Long): Long

    external fun epoch(h: Long): Long

    external fun current(h: Long, epoch: Long): Boolean

    external fun reached(h: Long, generation: Int, end: Long): Boolean

    external fun retire(h: Long)

    external fun detach(h: Long): Boolean

    external fun close(h: Long)
}

internal data class SignalCard(
    val plan: ProbePlan,
    val first: Long,
    val through: Long,
    val measured: Long,
    val totalObserved: Long,
    val gaps: Int,
    val clipped: Long,
    val drops: Long,
    val features: SignalFeatures,
    val proofs: List<SignalProof>,
    val short: Boolean,
)

/** All parser calls and JNI handle reads execute on the single request owner. */
internal class SignalIdReader(
    pool: Long,
    val plan: ProbePlan,
    block: Int,
    private val revision: Long,
    private val progress: (Long, Int) -> Unit = { _, _ -> },
    private val complete: (SignalCard) -> Unit,
) : PoolRoute.Reader {
    private val timing = LongArray(16)
    private val iq = FloatArray(4100)
    private val mag = DoubleArray(if (plan.adsb) 16384 else 0)
    private val mpx = FloatArray(if (plan.rds) 4104 else 0)
    private val extra = LongArray(4 * (7 + 2 + 12)) // Air sync, validated headers, balloon proofs
    private val weather = ShortArray(if (plan.weather) 8192 else 0)
    private val weatherMeta = IntArray(4)
    private val frame = ByteArray(30)
    private val h =
        SignalIdNative.open(
            pool,
            plan.rate,
            plan.center,
            plan.target,
            block,
            ProcessingRates.queueBlocks(plan.rate, block),
            plan.bandwidth,
            plan.selectedWidth,
            plan.flags,
        )
    private var probe: SignalProbe? = null
    // Native supplies the equivalent noise bandwidths of the actual analysis filters.
    // One read per observation, not per block, and the wide box already scales its noise.
    private val noiseModel by lazy {
        if (plan.wideFeatures) SignalNoiseModel()
        else {
            val values = DoubleArray(2)
            SignalIdNative.noiseCalibration(h, values)
            SignalNoiseModel(values[0], values[1])
        }
    }
    private var n = 0
    private val budget = plan.rate * (if (plan.spectrumOnly) 2L else 5L)
    private var used = 0L
    private var contiguous = 0L
    private var gaps = 0
    private var clipped = 0L
    private var detached = false
    private var sealed = false
    private var expected: Long? = null
    private val confirmed = linkedMapOf<Pair<String, String>, SignalProof>()
    val observedThrough
        get() = expected

    override val waitSignal
        get() = SignalIdNative.signal(h)

    override fun read(): PoolRoute.Stamp? {
        if (sealed) return null
        n = SignalIdNative.read(h, timing, iq, mag, mpx, frame, (budget - used).toInt())
        return if (n < 0) null
        else
            PoolRoute.Stamp(timing[0], timing[1].toInt(), timing[2], revision, timing[3], timing[4])
    }

    override fun current(epoch: Long) = SignalIdNative.current(h, epoch)

    override fun epoch() = SignalIdNative.epoch(h)

    override fun reached(fence: PoolRoute.Fence) =
        SignalIdNative.reached(h, fence.generation, fence.through)

    override fun gap() {
        probe
            ?.results()
            ?.filter { it.strength == Strength.CONFIRMED }
            ?.forEach { proof -> retain(proof) }
        probe?.close()
        probe = null
        expected = null
        contiguous = 0
        clipped = 0
        gaps++
        progress(used, gaps)
    }

    private fun retain(proof: SignalProof) {
        val key = proof.decoder to proof.name
        val prior = confirmed[key]
        confirmed[key] =
            if (prior == null) proof
            else
                prior.copy(
                    count = prior.count + proof.count,
                    firstSample = minOf(prior.firstSample, proof.firstSample),
                    lastSample = maxOf(prior.lastSample, proof.lastSample),
                )
    }

    override fun deliver(stamp: PoolRoute.Stamp, current: () -> Boolean) {
        if (!current()) return
        if (expected != null && (expected != timing[3] || probe?.origin != timing[5])) gap()
        val p =
            probe ?: SignalProbe(plan, timing[5], timing[14] * .5, noiseModel).also { probe = it }
        val a =
            if (plan.aisLane == null) 0
            else SignalIdNative.ais(h, p.levels[0], p.levels[1], p.offsets, p.recovered, false)
        val extended =
            if (plan.spectrumOnly) 0 else SignalIdNative.extra(h, extra, weather, weatherMeta)
        for (i in 0 until extended) p.extended(
            extra[4 * i].toInt(),
            extra[4 * i + 1].toInt(),
            extra[4 * i + 2],
            extra[4 * i + 3],
        )
        if (plan.weather) p.weatherSamples(weather, weatherMeta, timing[3])
        p.accept(n, timing, iq, mag, mpx, frame, a)
        used += timing[4] - timing[3]
        contiguous += timing[4] - timing[3]
        clipped += timing[13]
        expected = timing[4]
        progress(used, gaps)
        val proven = !plan.spectrumOnly && p.results().any { it.strength == Strength.CONFIRMED }
        if (used >= budget || contiguous >= plan.rate * 2L && proven) finishAccepted(current)
    }

    override fun finish(current: (() -> Boolean)?): Boolean {
        if (sealed) return true
        if (current?.invoke() != true) return false
        return finishAccepted(current)
    }

    private fun finishAccepted(current: () -> Boolean): Boolean {
        val p = probe ?: return false
        // Freeze the tap before calculating charts or publishing a card. Idempotent at natural EOF.
        check(detach()) { "Signal ID could not release its IQ slot" }
        sealed = true
        // Already delivered blocks are valid historical evidence. A gap arriving during detach
        // cannot revoke them; only consume the native tail while its stamp is still current.
        if (current() && plan.aisLane != null)
            SignalIdNative.ais(h, p.levels[0], p.levels[1], p.offsets, p.recovered, true)
        p.finish()
        val finalProofs = p.results()
        finalProofs.filter { it.strength == Strength.CONFIRMED }.forEach(::retain)
        val proofs =
            confirmed.values +
                finalProofs.filter {
                    it.strength != Strength.CONFIRMED && (it.decoder to it.name) !in confirmed
                }
        val result =
            SignalCard(
                plan,
                p.origin,
                expected ?: p.origin,
                contiguous,
                used,
                gaps,
                clipped,
                timing[15],
                if (plan.wideFeatures) {
                    val power = FloatArray(5001)
                    val noise = FloatArray(5001)
                    val info = DoubleArray(2)
                    val count = SignalIdNative.box(h, power, noise, info)
                    p.features.wide(power, noise, count, info[0], info[1])
                } else p.features.finish(),
                proofs.sortedWith(
                    compareByDescending<SignalProof> { it.strength }.thenByDescending { it.count }
                ),
                contiguous < plan.rate * 2L,
            )
        complete(result)
        return true
    }

    override fun detach(): Boolean {
        if (!detached) detached = SignalIdNative.detach(h)
        return detached
    }

    override fun retire() = SignalIdNative.retire(h)

    override fun release() {
        try {
            probe?.close()
        } finally {
            SignalIdNative.close(h)
        }
    }
}
