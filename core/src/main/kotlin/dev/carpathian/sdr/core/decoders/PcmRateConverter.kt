package dev.carpathian.sdr.core.decoders

import kotlin.math.*

/**
 * Streaming 49-tap windowed-sinc conversion, persistent filter/phase across blocks. Grid indices
 * map to sourceRate/targetRate exactly; 24 source samples of lookahead. Initial unavailable history
 * is zero. finish() evaluates only remaining in-range sample positions, omitting unavailable future
 * FIR taps at the finite boundary. Worker only. Pass-through at equal rate has no delay.
 */
class PcmRateConverter(
    private val sourceRate: Int,
    private val targetRate: Int,
    firstSample: Long,
    private val output: (FloatArray, Int, Long) -> Unit,
) {
    private val history = FloatArray(128)
    private val scratch = FloatArray(2048)
    private val origin = firstSample
    private var finished = false
    private var end = firstSample
    private var tick = ceil(firstSample.toDouble() * targetRate / sourceRate).toLong()
    private val cutoff = 0.45 * min(1.0, targetRate.toDouble() / sourceRate)

    init {
        require(sourceRate in 8000..96000 && targetRate in 8000..96000 && firstSample >= 0)
    }

    fun process(pcm: FloatArray, count: Int, firstSample: Long) {
        check(!finished) { "PCM after EOF requires a new converter" }
        require(count in 0..pcm.size && firstSample == end)
        if (sourceRate == targetRate) {
            output(pcm, count, firstSample)
            end += count
            return
        }
        var size = 0
        var firstTick = tick
        repeat(count) { i ->
            history[(end % history.size).toInt()] = pcm[i].let { if (it.isFinite()) it else 0f }
            end++
            while (floor(tick.toDouble() * sourceRate / targetRate).toLong() + 24 < end) {
                val position = tick.toDouble() * sourceRate / targetRate
                val center = floor(position).toLong()
                var sum = 0.0
                var norm = 0.0
                for (k in -24..24) {
                    val distance = center + k - position
                    val a = 2 * cutoff * distance
                    val sinc = if (abs(a) < 1e-10) 1.0 else sin(PI * a) / (PI * a)
                    val w = 2 * cutoff * sinc * (0.5 + 0.5 * cos(PI * distance / 25))
                    val index = center + k
                    if (index >= origin) sum += history[(index % history.size).toInt()] * w
                    norm += w
                }
                scratch[size++] = (sum / norm).toFloat()
                tick++
                if (size == scratch.size) {
                    output(scratch, size, firstTick)
                    size = 0
                    firstTick = tick
                }
            }
        }
        if (size > 0) output(scratch, size, firstTick)
    }

    /**
     * Natural EOF only, worker thread. Flush held filter positions WITHIN the actual source
     * duration, not a synthetic audio postamble. Missing future taps are omitted and the finite
     * kernel renormalized. Idempotent; never called for seek/retune/cancel. No samples at or beyond
     * the real source end are emitted.
     */
    fun finish() {
        if (finished) return
        finished = true
        if (sourceRate == targetRate) return
        var size = 0
        var firstTick = tick
        while (tick.toDouble() * sourceRate / targetRate < end) {
            val position = tick.toDouble() * sourceRate / targetRate
            val center = floor(position).toLong()
            var sum = 0.0
            var norm = 0.0
            for (k in -24..24) {
                val index = center + k
                if (index >= end) continue // outside finite input, not zero-valued audio
                val distance = index - position
                val a = 2 * cutoff * distance
                val sinc = if (abs(a) < 1e-10) 1.0 else sin(PI * a) / (PI * a)
                val w = 2 * cutoff * sinc * (0.5 + 0.5 * cos(PI * distance / 25))
                if (index >= origin) sum += history[(index % history.size).toInt()] * w
                norm += w
            }
            scratch[size++] = if (abs(norm) > 1e-12) (sum / norm).toFloat() else 0f
            tick++
            if (size == scratch.size) {
                output(scratch, size, firstTick)
                size = 0
                firstTick = tick
            }
        }
        if (size > 0) output(scratch, size, firstTick)
    }
}
