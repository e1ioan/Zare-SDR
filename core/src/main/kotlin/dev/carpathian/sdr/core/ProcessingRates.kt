package dev.carpathian.sdr.core

/** Initial acquisition choice when a source has no saved rate. */
const val DEFAULT_IQ_SAMPLE_RATE = 1_024_000

/** Clocks and bounded FIR feasibility from native/common/complex_rate_converter.h. */
object ProcessingRates {
    const val CHANNEL = 256_000
    const val AUDIO = 64_000
    const val AIS = 128_000
    const val ADSB_MIN = 2_000_000
    const val ADSB_SCANNER = 2_048_000
    const val MAX_INPUT = 10_000_000

    fun queueBlocks(rate: Int, block: Int): Int {
        require(rate > 0 && block > 0)
        return ((rate * 150L + block * 1000L - 1) / (block * 1000L)).toInt().coerceIn(8, 512)
    }

    fun gcd(a: Int, b: Int): Int {
        var x = a
        var y = b
        while (y != 0) {
            val r = x % y
            x = y
            y = r
        }
        return x
    }

    fun converts(input: Int, output: Int, taps: Int): Boolean {
        if (output !in 8000..input || input > MAX_INPUT || taps !in 3..4097 || taps % 2 == 0)
            return false
        val phases = output / gcd(input, output)
        return phases <= 128 && phases.toLong() * taps <= 262144
    }

    fun m17(rate: Int): Boolean = fourFsk(rate)

    fun fourFsk(rate: Int): Boolean =
        rate in 48000..MAX_INPUT && converts(rate / fskStride(rate), 48000, 255)

    fun coarse(rate: Int): Boolean =
        converts(rate, CHANNEL, (2 * ((24L * rate + CHANNEL - 1) / CHANNEL) + 1).toInt())

    fun vfo(rate: Int): Boolean {
        if (rate !in 8000..MAX_INPUT) return false
        var effective = rate
        while (effective < CHANNEL) effective *= 2
        return coarse(effective)
    }

    fun blockLimit(rate: Int): Int =
        minOf(16384L, rate.toLong() * 1024 / AUDIO, 8192L * fskStride(rate)).toInt()

    fun fitsRawBlock(rate: Int) = blockLimit(rate) == 16384

    fun acars(rate: Int) = rate in AUDIO..MAX_INPUT

    fun ism(rate: Int) = coarse(rate) && rate >= 330002

    fun fskStride(rate: Int): Int {
        val target = 500000
        var stride = maxOf(1, rate / target)
        while (rate % stride != 0) --stride
        return stride
    }

    fun adsb(rate: Int): Int? {
        if (rate == ADSB_MIN || rate == ADSB_SCANNER) return rate
        val taps = (2 * ((75L * rate + 7_999_999) / 8_000_000) + 1).toInt()
        return when {
            converts(rate, ADSB_SCANNER, taps) -> ADSB_SCANNER
            converts(rate, ADSB_MIN, taps) -> ADSB_MIN
            else -> null
        }
    }
}
