package dev.carpathian.sdr.core.decoders.ism

import dev.carpathian.sdr.core.ProcessingRates

import dev.carpathian.sdr.core.IqRatePlan
import dev.carpathian.sdr.core.PooledRateClock
import dev.carpathian.sdr.core.decoders.IqClock
import kotlin.math.*

sealed interface IsmEvent {
    data class Gap(val reason: String) : IsmEvent

    data class Reading(
        val source: IqClock,
        val observedSample: Long,
        val signalSampleTwice: Long,
        val reading: IsmReading,
    ) : IsmEvent

    data class End(val source: IqClock?, val nextSample: Long?) : IsmEvent
}

/**
 * Centered narrow-band OOK decoding with a 256 kHz envelope grid and original complex-sample
 * provenance. Accepts IQ or an owned sparse pulse batch.
 */
class IsmIqEngine(private val frontendFactory: ((IqClock) -> IsmFrontend?)? = null) :
    AutoCloseable {
    private var source: IqClock? = null
    private var next: Long? = null
    private var pulseOrigin: Long? = null
    private var closed = false
    private var frontend: IsmFrontend? = null
    private var pulses: IsmPulseDecoder? = null
    private var fsk: IsmFskDecoder? = null
    private var retiredFskBursts = 0L
    private var retiredFskLong = 0L
    val fskBursts
        get() = retiredFskBursts + (fsk?.bursts ?: 0L)

    val fskDiscardedLong
        get() = retiredFskLong + (fsk?.discardedLong ?: 0L)

    private fun retireFsk() {
        retiredFskBursts += fsk?.bursts ?: 0
        retiredFskLong += fsk?.discardedLong ?: 0
        fsk = null
    }

    private var output: MutableList<IsmEvent>? = null
    private val recent = LinkedHashMap<String, Long>()

    fun process(
        iq: ByteArray,
        count: Int,
        first: Long,
        clock: IqClock,
        discontinuity: String? = null,
    ): List<IsmEvent> {
        validate(iq, count, first, clock)
        check(!closed)
        val restart =
            source != clock || next != first || pulseOrigin != null || discontinuity != null
        return processEvents(count, first, clock, restart, discontinuity) {
            if (restart)
                frontend = frontendFactory?.invoke(clock) ?: PortableIsmFrontend(clock.sampleRate)
            val batch = checkNotNull(frontend).process(iq, count, first)
            check(batch.count in 0..IsmPulseBatch.CAPACITY)
            var prior = -1
            for (n in 0 until batch.count) {
                val offset = batch.offsets[n]
                check(offset in 0 until count && offset > prior && batch.types[n] in 0..2)
                prior = offset
            }
            batch
        }
    }

    /** Validate the complete sparse batch before changing clock, pulse or repeat state. */
    fun processPulses(
        batch: IsmPulseBatch,
        countComplex: Int,
        firstComplex: Long,
        clock: IqClock,
        fskBatch: IsmFskBatch? = null,
    ): List<IsmEvent> {
        check(!closed)
        validateRange(countComplex, firstComplex, clock, pooled = true)
        val priorOrigin = pulseOrigin?.takeIf { source == clock && next == firstComplex }
        val origin = priorOrigin ?: firstComplex
        val stride = clock.sampleRate / 256000
        val elapsed = firstComplex - origin
        val rateClock = PooledRateClock(clock.sampleRate, 256000)
        val rational = !IqRatePlan.integerDecimable(clock.sampleRate, 256000)
        val envelopeTicks =
            if (rational) rateClock.through(elapsed + countComplex) - rateClock.through(elapsed)
            else (elapsed + countComplex) / stride - elapsed / stride
        require(batch.count in 0..IsmPulseBatch.CAPACITY && batch.count <= envelopeTicks)
        var prior = -1
        for (n in 0 until batch.count) {
            val offset = batch.offsets[n]
            require(offset in 0 until countComplex && offset > prior)
            val tick = elapsed + offset
            if (rational) require(rateClock.through(tick + 1) > rateClock.through(tick))
            else require(tick % stride == (stride - 1).toLong())
            val high = batch.highs[n]
            val gap = batch.gaps[n]
            require(high.isFinite() && high > 0 && gap.isFinite())
            require(
                when (batch.types[n]) {
                    0 -> gap == 0.0
                    1 -> gap > 0
                    2 -> gap >= 650
                    else -> false
                }
            )
            prior = offset
        }
        fskBatch?.validate(clock, elapsed, countComplex)
        return processEvents(
            countComplex,
            firstComplex,
            clock,
            priorOrigin == null,
            null,
            fskBatch,
        ) {
            pulseOrigin = origin
            batch
        }
    }

    private inline fun processEvents(
        countComplex: Int,
        firstComplex: Long,
        clock: IqClock,
        restart: Boolean,
        discontinuity: String?,
        fskBatch: IsmFskBatch? = null,
        readBatch: () -> IsmPulseBatch,
    ): List<IsmEvent> {
        val events = ArrayList<IsmEvent>()
        output = events
        try {
            if (restart) {
                events.add(reset(discontinuity ?: "Source/segment/clock changed"))
                startParser(clock)
            }
            val batch = readBatch()
            val parser = checkNotNull(pulses)
            for (n in 0 until batch.count) {
                val tick = firstComplex + batch.offsets[n]
                when (batch.types[n]) {
                    0 -> parser.lowStarted()
                    1 -> parser.low(batch.highs[n], batch.gaps[n], tick, true)
                    2 -> parser.low(batch.highs[n], batch.gaps[n], tick)
                }
            }
            if (fskBatch != null) {
                val demod = fsk ?: IsmFskDecoder(clock).also { fsk = it }
                demod.process(fskBatch, firstComplex) { reading, sample, corrected ->
                    publishReading(clock, reading, sample, corrected)
                }
                // OOK and FSK can complete packets in the same block.
                // Preserve one monotonic source-clock publication order.
                if (events.size > 1)
                    events.sortBy {
                        if (it is IsmEvent.Reading) it.observedSample else Long.MIN_VALUE
                    }
            } else retireFsk()
            next = firstComplex + countComplex
        } finally {
            output = null
        }
        return events.toList()
    }

    private fun startParser(clock: IqClock) {
        source = clock
        val delay = 16 * (clock.sampleRate / 256000)
        pulses = IsmPulseDecoder { reading, sample ->
            val corrected =
                if (!IqRatePlan.integerDecimable(clock.sampleRate, 256000)) {
                    // Coarse group delay derives from the original input rate.
                    PooledRateClock(clock.sampleRate, 256000)
                        .correctedTwice(sample, checkNotNull(pulseOrigin), 0)
                } else 2 * sample - delay
            publishReading(clock, reading, sample, corrected)
        }
    }

    private fun publishReading(clock: IqClock, reading: IsmReading, sample: Long, corrected: Long) {
        val key =
            reading.model +
                ":" +
                reading.deviceId +
                ":" +
                reading.channel +
                ":" +
                reading.channelCenterHz +
                ":" +
                reading.bits.hex
        val previous = recent[key]
        if (previous == null || sample - previous > clock.sampleRate / 2) {
            if (recent.size == 128) recent.remove(recent.keys.first())
            recent.remove(key)
            recent[key] = sample
            if (corrected >= 0) output!!.add(IsmEvent.Reading(clock, sample, corrected, reading))
        }
    }

    fun reset(reason: String): IsmEvent.Gap {
        check(!closed)
        source = null
        next = null
        pulseOrigin = null
        frontend?.close()
        frontend = null
        pulses = null
        retireFsk()
        recent.clear()
        return IsmEvent.Gap(reason.take(200))
    }

    fun finish(): List<IsmEvent> {
        check(!closed)
        val events = ArrayList<IsmEvent>()
        output = events
        try {
            val clock = source
            val end = next
            if (clock != null && end != null)
                fsk?.finish(end - 1) { reading, sample, corrected ->
                    publishReading(clock, reading, sample, corrected)
                }
        } finally {
            output = null
        }
        closed = true
        frontend?.close()
        frontend = null
        pulses = null
        retireFsk()
        events.add(IsmEvent.End(source, next))
        return events.toList()
    }

    override fun close() {
        closed = true
        frontend?.close()
        frontend = null
        pulses = null
        retireFsk()
        recent.clear()
    }

    companion object {
        const val MAX_COMPLEX_SAMPLES = 16384

        /** Select a narrow channel, not the whole 863–870 MHz band at once. */
        fun acceptsCenter(center: Long) =
            center in 433050000..434790000 || center in 863000000..870000000

        fun accepts(rate: Int, center: Long) =
            (dev.carpathian.sdr.core.IqRatePlan.integerDecimable(rate, 256000) &&
                ProcessingRates.coarse(rate) &&
                ProcessingRates.fitsRawBlock(rate)) && acceptsCenter(center)

        fun acceptsPool(rate: Int, center: Long) =
            ProcessingRates.ism(rate) && acceptsCenter(center)

        fun validate(iq: ByteArray, count: Int, first: Long, clock: IqClock) {
            require(count <= iq.size / 2)
            validateRange(count, first, clock)
        }

        private fun validateRange(
            count: Int,
            first: Long,
            clock: IqClock,
            pooled: Boolean = false,
        ) {
            val accepted =
                if (pooled) acceptsPool(clock.sampleRate, clock.hardwareCenterHz)
                else accepts(clock.sampleRate, clock.hardwareCenterHz)
            require(accepted) {
                "ISM OOK: unsupported sample rate or center outside 433.05–434.79 / 863–870 MHz"
            }
            require(
                count in 1..MAX_COMPLEX_SAMPLES && first >= 0 && first <= Long.MAX_VALUE / 2 - count
            )
            clock.utcMillis(first)
            clock.utcMillis(first + count)
        }
    }
}
