package dev.carpathian.sdr.core

/** Rate properties and original-sample arithmetic, independent of device/encoding. */
object IqRatePlan {
    fun integerDecimable(input: Int, output: Int) =
        output > 0 && input >= output && input % output == 0

    fun acarsFactor(rate: Int): Int =
        (1..80)
            .filter { rate % it == 0 && rate / it >= 64000 }
            .minByOrNull { kotlin.math.abs(rate / it - 128000) } ?: error("Infeasible ACARS rate")

    fun samplesForOutput(ordinal: Long, input: Int, output: Int, ceil: Boolean = false): Long {
        require(ordinal >= 0 && input > 0 && output > 0)
        val whole = Math.multiplyExact(ordinal / output, input.toLong())
        val part = (ordinal % output) * input
        return Math.addExact(whole, (part + if (ceil) output - 1 else 0) / output)
    }
}

/** Floor-scheduled pooled coarse converter; all coordinates remain on the original IQ clock. */
class PooledRateClock(private val input: Int, private val output: Int) {
    init {
        require(input >= 256000 && output > 0 && 256000 % output == 0)
    }

    fun through(inputCount: Long): Long =
        inputCount / input * output + ((inputCount % input + 1) * output - 1) / input

    fun offset(ordinal: Long, elapsed: Long): Int =
        Math.toIntExact(IqRatePlan.samplesForOutput(ordinal, input, output) - 1 - elapsed)

    /** Delay after the coarse converter, expressed as ticks at its fixed 256 kHz output. */
    fun correctedTwice(tick: Long, origin: Long, afterCoarseTicks: Int): Long {
        val ordinal = through(tick - origin + 1)
        val fraction = ((ordinal % output * input) % output) * (256000 / output)
        val coarseHalf = (24L * input + 255999) / 256000
        val delay = coarseHalf * 256000 + input.toLong() * afterCoarseTicks
        return 2 * tick + Math.floorDiv(2 * fraction - 2 * delay + 128000, 256000)
    }
}
