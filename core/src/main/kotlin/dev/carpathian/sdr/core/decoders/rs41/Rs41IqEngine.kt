package dev.carpathian.sdr.core.decoders.rs41

import dev.carpathian.sdr.core.IqRatePlan
import dev.carpathian.sdr.core.PooledRateClock
import dev.carpathian.sdr.core.ProcessingRates
import dev.carpathian.sdr.core.decoders.*
import kotlin.math.*

sealed interface Rs41Event {
    data class Gap(val reason: String) : Rs41Event

    data class Frame(
        val source: ReceivedClock,
        val observedSample: Long,
        val signalSampleTwice: Long,
        val frame: Rs41Frame,
    ) : Rs41Event

    data class End(val source: ReceivedClock?, val nextSample: Long?) : Rs41Event
}

/**
 * Centered single-channel RS41 IQ decoding with a 64 kHz discriminator and original source tick
 * provenance. The frontend can supply owned discriminator batches.
 */
class Rs41IqEngine(private val frontendFactory: ((IqClock) -> Rs41Frontend?)? = null) :
    AutoCloseable {
    private var source: IqClock? = null
    private var next: Long? = null
    private var demodulatedOrigin: Long? = null
    private var closed = false
    private var frontend: Rs41Frontend? = null
    private var demod: Rs41Demodulator? = null
    var rejectedCandidates = 0L
        private set

    private var tick = 0L
    private var delayTwice = 0L
    private var output: MutableList<Rs41Event>? = null
    private val recent = LinkedHashMap<String, Long>()

    fun process(
        iq: ByteArray,
        count: Int,
        first: Long,
        clock: IqClock,
        discontinuity: String? = null,
    ): List<Rs41Event> {
        validate(iq, count, first, clock)
        check(!closed)
        val restart =
            source != clock || next != first || demodulatedOrigin != null || discontinuity != null
        return processFrames(count, first, clock, restart, discontinuity) {
            if (restart)
                frontend = frontendFactory?.invoke(clock) ?: PortableRs41Frontend(clock.sampleRate)
            val batch = checkNotNull(frontend).process(iq, count)
            check(
                batch.count in 0..MAX_DISCRIMINATOR_SAMPLES &&
                    batch.count <= batch.samples.size &&
                    batch.count <= batch.offsets.size
            )
            for (n in 0 until batch.count) check(
                batch.offsets[n] in 0 until count &&
                    (n == 0 || batch.offsets[n] > batch.offsets[n - 1])
            )
            batch
        }
    }

    /**
     * Consume an owned 64 kHz discriminator batch on the original IQ clock. After a reset, its grid
     * starts at 2 * stride - 1 because the first FIR result has no predecessor. A zero-output block
     * still advances the IQ clock.
     */
    fun processDemodulated(
        batch: Rs41DemodulatedBatch,
        countComplex: Int,
        firstComplex: Long,
        clock: IqClock,
    ): List<Rs41Event> {
        check(!closed)
        validateRange(countComplex, firstComplex, clock, pooled = true)
        val priorOrigin = demodulatedOrigin?.takeIf { source == clock && next == firstComplex }
        val origin = priorOrigin ?: firstComplex
        val elapsed = firstComplex - origin
        val rateClock = PooledRateClock(clock.sampleRate, 64000)
        require(batch.count in 0..minOf(batch.samples.size, batch.offsets.size))
        if (!IqRatePlan.integerDecimable(clock.sampleRate, 64000)) {
            val emitted = maxOf(1, rateClock.through(elapsed))
            val through = maxOf(1, rateClock.through(elapsed + countComplex))
            require(batch.count.toLong() == through - emitted)
            for (n in 0 until batch.count) {
                val offset = rateClock.offset(emitted + n + 1, elapsed)
                require(batch.samples[n].isFinite() && batch.offsets[n] == offset)
            }
        } else {
            val stride = clock.sampleRate / 64000
            val firstOutput = 2 * stride - 1
            val firstOffset =
                if (elapsed <= firstOutput) (firstOutput - elapsed).toInt()
                else ((stride - (elapsed - firstOutput) % stride) % stride).toInt()
            val expected =
                if (firstOffset >= countComplex) 0
                else 1 + (countComplex - 1 - firstOffset) / stride
            require(batch.count == expected)
            for (n in 0 until batch.count) {
                require(batch.samples[n].isFinite() && batch.offsets[n] == firstOffset + n * stride)
            }
        }
        return processFrames(countComplex, firstComplex, clock, priorOrigin == null, null) {
            demodulatedOrigin = origin
            batch
        }
    }

    private inline fun processFrames(
        countComplex: Int,
        firstComplex: Long,
        clock: IqClock,
        restart: Boolean,
        discontinuity: String?,
        readBatch: () -> Rs41DemodulatedBatch,
    ): List<Rs41Event> {
        val events = ArrayList<Rs41Event>()
        output = events
        try {
            if (restart) {
                events.add(reset(discontinuity ?: "Source/segment/clock changed"))
                startModem(clock)
            }
            val batch = readBatch()
            val modem = checkNotNull(demod)
            for (n in 0 until batch.count) {
                tick = firstComplex + batch.offsets[n]
                modem.push(batch.samples[n], tick)
            }
            next = firstComplex + countComplex
        } finally {
            output = null
        }
        return events.toList()
    }

    private fun startModem(clock: IqClock) {
        source = clock
        val stride = clock.sampleRate / 64000
        val length = 32 * stride + 1
        delayTwice = (length - 1).toLong() + stride
        demod =
            Rs41Demodulator(64000, onRejected = { rejectedCandidates++ }) { frame, _ ->
                val key = frame.serial + ":" + frame.frameNumber
                val prior = recent[key]
                if (prior == null || tick - prior > clock.sampleRate / 4) {
                    if (recent.size == 128) recent.remove(recent.keys.first())
                    recent.remove(key)
                    recent[key] = tick
                    val demodDelay = demod?.delaySamples ?: 0
                    val corrected =
                        if (!IqRatePlan.integerDecimable(clock.sampleRate, 64000)) {
                            // 188 source ticks + 64 at 256 kHz + half a 64 kHz tick, then modem
                            // delay.
                            PooledRateClock(clock.sampleRate, 64000)
                                .correctedTwice(
                                    tick,
                                    checkNotNull(demodulatedOrigin),
                                    66 + 4 * demodDelay,
                                )
                        } else 2 * tick - delayTwice - 2L * demodDelay * stride
                    if (corrected >= 0) output!!.add(Rs41Event.Frame(clock, tick, corrected, frame))
                }
            }
    }

    fun reset(reason: String): Rs41Event.Gap {
        check(!closed)
        source = null
        next = null
        demodulatedOrigin = null
        frontend?.close()
        frontend = null
        demod = null
        recent.clear()
        return Rs41Event.Gap(reason.take(200))
    }

    fun finish(): List<Rs41Event> {
        check(!closed)
        closed = true
        frontend?.close()
        frontend = null
        demod = null
        return listOf(Rs41Event.End(source, next))
    }

    override fun close() {
        closed = true
        frontend?.close()
        frontend = null
        demod = null
        recent.clear()
    }

    companion object {
        const val MAX_COMPLEX_SAMPLES = 16384
        const val MAX_DISCRIMINATOR_SAMPLES = MAX_COMPLEX_SAMPLES / 16

        private fun acceptsCenter(center: Long) = center in 400150000..406000000

        fun accepts(rate: Int, center: Long) =
            (dev.carpathian.sdr.core.IqRatePlan.integerDecimable(rate, 64000) &&
                ProcessingRates.coarse(rate) &&
                ProcessingRates.fitsRawBlock(rate)) && acceptsCenter(center)

        fun acceptsPool(rate: Int, center: Long) =
            ProcessingRates.coarse(rate) && acceptsCenter(center)

        fun validate(iq: ByteArray, count: Int, first: Long, source: IqClock) {
            require(count <= iq.size / 2)
            validateRange(count, first, source)
        }

        private fun validateRange(
            count: Int,
            first: Long,
            source: IqClock,
            pooled: Boolean = false,
        ) {
            val accepted =
                if (pooled) acceptsPool(source.sampleRate, source.hardwareCenterHz)
                else accepts(source.sampleRate, source.hardwareCenterHz)
            require(accepted) { "RS41: unsupported sample rate or center outside 400.15..406 MHz" }
            require(count in 1..MAX_COMPLEX_SAMPLES)
            require(first >= 0 && first <= Long.MAX_VALUE / 2 - count)
            source.utcMillis(first)
            source.utcMillis(first + count)
        }
    }
}

/**
 * Offline original-rate FM discriminator WAV validation; NOT a registered voice-WAV plugin. No
 * playback resampling or fictional IQ clock.
 */
class Rs41AudioEngine : AutoCloseable {
    fun diagnostics() = listOf(demod?.syncCount, demod?.frameAttempts)

    private var source: PacketClock? = null
    private var next: Long? = null
    private var closed = false
    private var demod: Rs41Demodulator? = null
    private var output: MutableList<Rs41Event>? = null
    private val recent = LinkedHashMap<String, Long>()

    fun process(pcm: FloatArray, count: Int, first: Long, clock: PacketClock): List<Rs41Event> {
        require(
            clock.sampleRate in 16000..96000 &&
                count in 1..32768 &&
                count <= pcm.size &&
                first >= 0 &&
                first <= Long.MAX_VALUE / 2 - count
        )
        require((0 until count).all { pcm[it].isFinite() })
        clock.utcMillis(first + count)
        check(!closed)
        val events = ArrayList<Rs41Event>()
        output = events
        try {
            if (source != clock || next != first) {
                events.add(Rs41Event.Gap("Source/segment/clock changed"))
                recent.clear()
                source = clock
                demod =
                    Rs41Demodulator(clock.sampleRate) { frame, tick ->
                        val key = frame.serial + ":" + frame.frameNumber
                        if (recent[key]?.let { tick - it > clock.sampleRate / 4 } != false) {
                            if (recent.size == 128) recent.remove(recent.keys.first())
                            recent.remove(key)
                            recent[key] = tick
                            val corrected = 2 * tick - 2L * (demod?.delaySamples ?: 0)
                            if (corrected >= 0)
                                output!!.add(Rs41Event.Frame(clock, tick, corrected, frame))
                        }
                    }
            }
            for (i in 0 until count) demod!!.push(pcm[i].toDouble(), first + i)
            next = first + count
        } finally {
            output = null
        }
        return events.toList()
    }

    fun finish(): List<Rs41Event> {
        check(!closed)
        closed = true
        demod = null
        return listOf(Rs41Event.End(source, next))
    }

    override fun close() {
        closed = true
        demod = null
        recent.clear()
    }
}
