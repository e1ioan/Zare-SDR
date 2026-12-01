package dev.carpathian.sdr.core.decoders.adsb

import dev.carpathian.sdr.core.decoders.IqClock

sealed interface AdsbEvent {
    data class Gap(val reason: String) : AdsbEvent

    data class Frame(
        val source: IqClock,
        val preambleSample: Long,
        val observedSample: Long,
        val decoded: ValidatedModeS,
    ) : AdsbEvent

    data class End(val source: IqClock?, val nextSample: Long?) : AdsbEvent
}

/** Owns parser continuity and the one normalized native detector. */
class AdsbIqEngine(private val frontendFactory: AdsbFrontendFactory? = null) : AutoCloseable {
    private var native: AdsbFrontend? = null
    private var rawInput = false
    private var output: MutableList<AdsbEvent>? = null
    private val parser = ModeSParser()
    private var source: IqClock? = null
    private var next: Long? = null
    private var nextScanner = 0L
    private var firstEligible = 0L
    private var closed = false
    val crcFailures
        get() = parser.crcFailures

    val unverifiedParity
        get() = parser.unverifiedParity

    val unsupported
        get() = parser.unsupported

    var candidates = 0L
        private set
    var frames = 0L
        private set

    /** v4 raw-IQ adapter. Native code uses the pool's CU8 conversion and shared DSP. */
    fun process(iq: ByteArray, count: Int, first: Long, clock: IqClock,
                discontinuity: String? = null): List<AdsbEvent> {
        validate(iq, count, first, clock)
        check(!closed)
        val events = ArrayList<AdsbEvent>()
        output = events
        try {
            if (source != clock || next != first || discontinuity != null || !rawInput) {
                events.add(reset(discontinuity ?: "Source/segment/clock changed"))
                source = clock
                rawInput = true
                native = frontendFactory?.invoke(clock, first, ::acceptCandidate)
                    ?: NativeAdsbFrontend(clock, first, ::acceptCandidate)
            }
            candidates += checkNotNull(native).process(iq, count)
            next = first + count
            return events.toList()
        } finally { output = null }
    }

    /** Owned normalized magnitudes prepared after the pool's one IQ conversion. */
    fun processMagnitudes(
        magnitudes: DoubleArray,
        countComplex: Int,
        firstComplex: Long,
        clock: IqClock,
    ): List<AdsbEvent> {
        require(accepts(clock.sampleRate, clock.hardwareCenterHz))
        return processPoolMagnitudes(
            magnitudes,
            countComplex,
            firstComplex,
            Math.addExact(firstComplex, countComplex.toLong()),
            firstComplex,
            firstComplex,
            clock,
        )
    }

    /** Source interval and scanner interval can each be empty independently (FIR startup/EOF). */
    fun processPoolMagnitudes(
        magnitudes: DoubleArray,
        count: Int,
        first: Long,
        through: Long,
        scannerFirst: Long,
        origin: Long,
        clock: IqClock,
    ): List<AdsbEvent> {
        check(!closed)
        require(fits(clock))
        require(
            first >= 0 &&
                through in first..(1L shl 50) &&
                through - first <= MAX_POOL_COMPLEX_SAMPLES
        )
        require(origin in 0..first && scannerFirst in 0..(1L shl 50))
        require(count in 0..minOf(magnitudes.size, MAX_POOL_COMPLEX_SAMPLES))
        require(count > 0 || through > first)
        if (!converted(clock)) require(scannerFirst == first && through - first == count.toLong())
        clock.utcMillis(through)
        for (n in 0 until count) require(magnitudes[n].isFinite() && magnitudes[n] >= 0)
        val events = ArrayList<AdsbEvent>()
        output = events
        try {
            if (source != clock || next != first || rawInput) {
                events.add(reset("Source/segment/clock changed"))
                source = clock
                nextScanner = scannerFirst
                firstEligible = first
                native =
                    NativeAdsbFrontend(
                        clock,
                        if (converted(clock)) origin else first,
                        scannerFirst,
                        ::acceptCandidate,
                    )
            }
            check(scannerFirst == nextScanner) { "Discontinuous ADS-B scanner clock" }
            next = through
            if (count > 0)
                candidates += (native as NativeAdsbFrontend).processMagnitudes(magnitudes, count)
            nextScanner += count
            return events.toList()
        } finally {
            output = null
        }
    }

    private fun acceptCandidate(bytes: ByteArray, preamble: Long, observed: Long): Boolean {
        val clock = checkNotNull(source)
        // The final scanner cell can straddle EOF. Never admit a candidate that ends
        // beyond the committed original IQ, including in the EOF-only short-frame scan.
        if (converted(clock) && (preamble < firstEligible || observed >= checkNotNull(next)))
            return false
        val decoded =
            parser.parse(ModeSFrame.fromBytes(bytes), observed, clock.sampleRate) ?: return false
        checkNotNull(output).add(AdsbEvent.Frame(clock, preamble, observed, decoded))
        frames++
        return true
    }

    fun reset(reason: String): AdsbEvent.Gap {
        check(!closed)
        native?.close()
        native = null
        rawInput = false
        parser.reset()
        source = null
        next = null
        return AdsbEvent.Gap(reason.take(200))
    }

    fun finish(): List<AdsbEvent> {
        check(!closed)
        val events = ArrayList<AdsbEvent>()
        output = events
        try {
            native?.let { candidates += it.finish(); it.close() }
            native = null
            events.add(AdsbEvent.End(source, next))
            closed = true
            return events.toList()
        } finally { output = null }
    }

    override fun close() {
        closed = true
        native?.close()
        native = null
        source = null
        parser.reset()
    }

    companion object {
        const val MAX_COMPLEX_SAMPLES = 32768
        const val MAX_POOL_COMPLEX_SAMPLES = 16384
        const val CENTER_HZ = 1_090_000_000L

        fun scannerRate(sourceRate: Int): Int? =
            dev.carpathian.sdr.core.ProcessingRates.adsb(sourceRate)

        fun fits(clock: IqClock) =
            scannerRate(clock.sampleRate) != null &&
                kotlin.math.abs(clock.hardwareCenterHz - CENTER_HZ) <=
                    clock.sampleRate / 2L - 750000

        fun converted(clock: IqClock) =
            scannerRate(clock.sampleRate) != clock.sampleRate || clock.hardwareCenterHz != CENTER_HZ

        /** Raw CU8 plugin has no pool channelizer. */
        fun accepts(rate: Int, center: Long) = center == CENTER_HZ && scannerRate(rate) == rate

        fun validate(iq: ByteArray, count: Int, first: Long, source: IqClock) {
            require(count <= iq.size / 2)
            validateRange(count, first, source)
        }

        private fun validateRange(count: Int, first: Long, source: IqClock) {
            require(accepts(source.sampleRate, source.hardwareCenterHz)) {
                "Raw ADS-B input must be centered on 1090 MHz at a native scanner clock"
            }
            require(count in 1..MAX_COMPLEX_SAMPLES && first >= 0)
            val stop = Math.addExact(first, count.toLong())
            require(stop <= (1L shl 50)) { "Sample ticks exceed exact fractional-time range" }
            source.utcMillis(first)
            source.utcMillis(stop)
        }
    }
}
