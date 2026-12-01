package dev.carpathian.sdr.core.decoders.rds

/**
 * Exact rational sample-clock relation for decimated MPX. The output time of sample i is origin +
 * i * 256000/171000 source frames, rounded to nearest sample. Output FIR group delay is removed
 * from timestamps.
 */
data class RdsSourceClock(
    val inputFirstSample: Long,
    val inputRate: Int = 256000,
    val outputRate: Int = 171000,
) {
    init {
        require(inputFirstSample >= 0 && inputRate == 256000 && outputRate == 171000)
    }

    fun sourceAt(outputSample: Long): Long {
        require(outputSample >= 0)
        // Avoid multiplying a large global source index; outputSample is segment-relative.
        val whole = outputSample / outputRate
        val fraction = outputSample % outputRate
        val offset =
            Math.addExact(
                Math.multiplyExact(whole, inputRate.toLong()),
                (fraction * inputRate + outputRate / 2) / outputRate,
            )
        return Math.addExact(inputFirstSample, offset)
    }
}
