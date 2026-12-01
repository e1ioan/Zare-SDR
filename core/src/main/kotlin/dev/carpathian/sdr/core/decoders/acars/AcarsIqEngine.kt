package dev.carpathian.sdr.core.decoders.acars

import dev.carpathian.sdr.core.IqRatePlan
import dev.carpathian.sdr.core.decoders.*
import kotlin.math.*

/**
 * Block provenance on the ORIGINAL complex-sample clock. Nested block clock is local 64 kHz PCM.
 */
data class AcarsIqReport(
    val block: AcarsBlock,
    override val source: IqClock,
    val channelHz: Long,
    override val observedSample: Long,
    val signalSampleTwice: Long,
) : PacketReport {
    override val protocol = "acars"
    val channelOffsetHz: Long
        get() = channelHz - source.hardwareCenterHz

    /** Fixed linear-filter delay corrected; not a calibrated RF arrival timestamp. */
    val receptionUtcMillis: Long?
        get() = source.utcMillis(signalSampleTwice / 2)
}

/**
 * All configured channels receive every CU8 block; there is no scan or hardware retuning. Bounded
 * moving-average CIC equivalent avoids growing integrator states. Channel FIR rejects adjacent
 * channels BEFORE envelope detection; existing PCM modem is reused.
 */
data class AcarsPcmBatch(val channels: Array<FloatArray>, val counts: IntArray)

interface AcarsChannelFrontend : AutoCloseable {
    fun process(iq: ByteArray, count: Int): AcarsPcmBatch
}

class AcarsIqEngine(
    val plan: AcarsChannelPlan,
    private val frontendFactory: ((AcarsChannelPlan, IqClock) -> AcarsChannelFrontend)? = null,
) : AutoCloseable {
    companion object {
        const val MAX_COMPLEX_SAMPLES = 16384

        fun validate(
            plan: AcarsChannelPlan,
            iq: ByteArray,
            count: Int,
            first: Long,
            source: IqClock,
        ) {
            require(count in 1..MAX_COMPLEX_SAMPLES && count <= iq.size / 2)
            require(first >= 0 && first <= Long.MAX_VALUE / 2 - count) {
                "Complex sample arithmetic overflow"
            }
            require(plan.accepts(source.sampleRate, source.hardwareCenterHz)) {
                "Incompatible rate/center/DC or band margin"
            }
            source.utcMillis(first)
            source.utcMillis(first + count)
        }

        private fun taps(coarseRate: Int): DoubleArray {
            val n = 129
            val f = 6500.0 / coarseRate
            val h =
                DoubleArray(n) { k ->
                    val t = k - (n - 1) / 2
                    (if (t == 0) 2 * f else sin(2 * PI * f * t) / (PI * t)) *
                        (0.42 - 0.5 * cos(2 * PI * k / (n - 1)) + 0.08 * cos(4 * PI * k / (n - 1)))
                }
            val sum = h.sum()
            return DoubleArray(n) { h[it] / sum }
        }
    }

    private var frontend: AcarsChannelFrontend? = null
    private var source: IqClock? = null
    private var next: Long? = null
    private var poolEpoch: Long? = null
    private var poolOrigin = 0L
    private var poolNextPcm = 0L
    private var channels = emptyArray<Channel>()
    private var closed = false
    var rejectedCandidates = 0L
        private set

    var acceptedBlocks = 0L
        private set

    private inner class Channel(val frequency: Long, val clock: IqClock, val origin: Long) {
        private val factor = IqRatePlan.acarsFactor(clock.sampleRate)
        private val coarseRate = clock.sampleRate / factor
        private val rational = !IqRatePlan.integerDecimable(clock.sampleRate, 128000)
        private val taps = taps(coarseRate)
        private var interpolationPhase = 0
        private var previousReal = 0.0
        private var previousImag = 0.0
        private val inv = 1.0 / factor
        private val hR0 = DoubleArray(factor)
        private val hI0 = DoubleArray(factor)
        private val hR1 = DoubleArray(factor)
        private val hI1 = DoubleArray(factor)
        private val hR2 = DoubleArray(factor)
        private val hI2 = DoubleArray(factor)
        private var sR0 = 0.0
        private var sI0 = 0.0
        private var sR1 = 0.0
        private var sI1 = 0.0
        private var sR2 = 0.0
        private var sI2 = 0.0
        private var pos = 0
        private var phase = 0
        private val firR = DoubleArray(256)
        private val firI = DoubleArray(256)
        private var firPos = 0
        private var firPhase = 0
        private val angle = -2 * PI * (frequency - clock.hardwareCenterHz) / clock.sampleRate
        private val cs = cos(angle)
        private val sn = sin(angle)
        private var oscR = 1.0
        private var oscI = 0.0
        private var oscTicks = 0
        private var carrier = 0.0
        private val alpha = 1 - exp(-2 * PI * 15 / 64000)
        private val pcm =
            FloatArray(
                ((MAX_COMPLEX_SAMPLES * 64000L + clock.sampleRate - 1) / clock.sampleRate).toInt() +
                    2
            )
        private var count = 0
        private var pcmNext = 0L
        private val pcmClock =
            PacketClock(
                clock.sourceId,
                clock.segmentId,
                64000,
                clock.hardwareCenterHz,
                frequency - clock.hardwareCenterHz,
                null,
            )
        private val modem = AcarsEngine()
        // Three D-point moving averages, then 129 taps at 128k. Twice source-tick delay.
        // The standalone byte-input gate remains at 1.024/2.048 MHz.
        private val delayTwice = 3L * (factor - 1) + 128L * factor

        /**
         * Channel-major block loop: no per-RF-sample iterator or push() dispatch. Local scalar
         * CIC/NCO state keeps ART's hot loop small; operation order is unchanged.
         */
        fun processBlock(iq: ByteArray, countComplex: Int) {
            val r0 = hR0
            val i0 = hI0
            val r1 = hR1
            val i1 = hI1
            val r2 = hR2
            val i2 = hI2
            var a = sR0
            var b = sI0
            var c = sR1
            var d = sI1
            var e = sR2
            var f = sI2
            var or = oscR
            var oi = oscI
            var ticks = oscTicks
            var p = pos
            var ph = phase
            val inverse = inv
            val decimate = factor
            val cosine = cs
            val sine = sn
            var n = 0
            while (n < countComplex) {
                val r = Cu8Input.sample(iq[2 * n])
                val i = Cu8Input.sample(iq[2 * n + 1])
                n++
                val x = r * or - i * oi
                val y = r * oi + i * or
                val nr = or * cosine - oi * sine
                oi = oi * cosine + or * sine
                or = nr
                if (++ticks == 4096) {
                    val norm = hypot(or, oi)
                    or /= norm
                    oi /= norm
                    ticks = 0
                    a = r0.sum()
                    b = i0.sum()
                    c = r1.sum()
                    d = i1.sum()
                    e = r2.sum()
                    f = i2.sum()
                }
                a += x - r0[p]
                r0[p] = x
                val x1 = a * inverse
                b += y - i0[p]
                i0[p] = y
                val y1 = b * inverse
                c += x1 - r1[p]
                r1[p] = x1
                val x2 = c * inverse
                d += y1 - i1[p]
                i1[p] = y1
                val y2 = d * inverse
                e += x2 - r2[p]
                r2[p] = x2
                f += y2 - i2[p]
                i2[p] = y2
                p = if (p + 1 == decimate) 0 else p + 1
                if (++ph == decimate) {
                    ph = 0
                    filtered(e * inverse, f * inverse)
                }
            }
            sR0 = a
            sI0 = b
            sR1 = c
            sI1 = d
            sR2 = e
            sI2 = f
            oscR = or
            oscI = oi
            oscTicks = ticks
            pos = p
            phase = ph
        }

        private fun filtered(x: Double, y: Double) {
            firR[firPos] = x
            firI[firPos] = y
            firPos = (firPos + 1) and 255
            if (!rational && ++firPhase < coarseRate / 64000) return
            firPhase = 0
            var real = 0.0
            var imag = 0.0
            var at = firPos
            for (k in taps.indices) {
                at = (at - 1) and 255
                real += taps[k] * firR[at]
                imag += taps[k] * firI[at]
            }
            if (rational) {
                interpolationPhase += 64000
                val oldReal = previousReal
                val oldImag = previousImag
                previousReal = real
                previousImag = imag
                if (interpolationPhase < coarseRate) return
                interpolationPhase -= coarseRate
                val fraction = (64000 - interpolationPhase) / 64000.0
                real = oldReal + (real - oldReal) * fraction
                imag = oldImag + (imag - oldImag) * fraction
            }
            val envelope = hypot(real, imag)
            carrier += alpha * (envelope - carrier)
            pcm[count++] = (envelope - carrier).toFloat()
        }

        fun acceptPcm(samples: FloatArray, size: Int) {
            check(count == 0 && size in 0..minOf(samples.size, pcm.size))
            samples.copyInto(pcm, endIndex = size)
            count = size
        }

        fun report(block: AcarsBlock): AcarsIqReport? {
            val pcmEnd = block.observedSample + 1
            val fraction = (pcmEnd % 64000) * (clock.sampleRate % 64000) % 64000
            val observed = origin + IqRatePlan.samplesForOutput(pcmEnd, clock.sampleRate, 64000) - 1
            val corrected = 2 * observed + 2 * fraction / 64000 - delayTwice
            if (corrected < 2 * origin) return null // never assign unknown pre-segment samples
            return AcarsIqReport(block, clock, frequency, observed, corrected)
        }

        fun drain(out: MutableList<PacketOutput>) {
            if (count == 0) return
            val before = modem.rejectedCandidates
            modem.process(pcm, count, pcmNext, pcmClock).forEach { block ->
                report(block)?.let {
                    out.add(PacketOutput.Data(it))
                    acceptedBlocks++
                }
            }
            rejectedCandidates += modem.rejectedCandidates - before
            pcmNext += count
            count = 0
        }

        fun finish(out: MutableList<PacketOutput>) {
            modem.finish().forEach { block ->
                report(block)?.let {
                    out.add(PacketOutput.Data(it))
                    acceptedBlocks++
                }
            }
        }
    }

    fun process(iq: ByteArray, count: Int, first: Long, clock: IqClock): List<PacketOutput> {
        validate(plan, iq, count, first, clock)
        check(!closed)
        val out = ArrayList<PacketOutput>()
        if (poolEpoch != null || source != clock || next != first) {
            reset()

            frontend = frontendFactory?.invoke(plan, clock)
            channels = Array(plan.channelsHz.size) { Channel(plan.channelsHz[it], clock, first) }
            source = clock
            out.add(PacketOutput.Gap("ACARS IQ source/segment/clock changed"))
        }
        val converted = frontend?.process(iq, count)
        if (converted != null) {
            check(
                converted.channels.size == channels.size && converted.counts.size == channels.size
            )
            channels.forEachIndexed { i, c ->
                c.acceptPcm(converted.channels[i], converted.counts[i])
            }
        } else for (channel in channels) channel.processBlock(iq, count)
        channels.forEach { it.drain(out) }
        next = first + count
        return out
    }

    /**
     * Consume a copied native pool batch on the modem reader. Source and plan identity must match
     * the attachment. The caller still owns the final epoch gate after decoding. A new attachment
     * uses a fresh engine.
     */
    fun processPoolPcm(
        batch: AcarsPcmBatch,
        firstPcm: Long,
        origin: Long,
        clock: IqClock,
        epoch: Long,
        sourceThrough: Long,
    ): List<PacketOutput> {
        check(!closed)
        require(plan.acceptsPool(clock.sampleRate, clock.hardwareCenterHz))
        require(epoch > 0 && firstPcm >= 0 && origin >= 0)
        require(sourceThrough > origin && sourceThrough <= Long.MAX_VALUE / 2)
        require(
            batch.channels.size == plan.channelsHz.size && batch.counts.size == plan.channelsHz.size
        )
        val count = batch.counts[0]
        require(count in 1..1024)
        for (c in batch.channels.indices) {
            require(batch.counts[c] == count && batch.channels[c].size >= count)
            for (i in 0 until count) require(batch.channels[c][i].isFinite())
        }
        val pcmEnd = Math.addExact(firstPcm, count.toLong())
        val elapsed = IqRatePlan.samplesForOutput(pcmEnd, clock.sampleRate, 64000, ceil = true)
        require(elapsed <= sourceThrough - origin)
        clock.utcMillis(origin)
        clock.utcMillis(sourceThrough)
        val prior = poolEpoch
        require(prior == null || epoch >= prior)
        val out = ArrayList<PacketOutput>()
        if (prior != epoch) {
            require(firstPcm == 0L)
            reset()
            channels = Array(plan.channelsHz.size) { Channel(plan.channelsHz[it], clock, origin) }
            source = clock
            poolEpoch = epoch
            poolOrigin = origin
            out.add(PacketOutput.Gap("ACARS pool source or continuity changed"))
        } else {
            require(clock == source && origin == poolOrigin && firstPcm == poolNextPcm)
        }
        channels.forEachIndexed { i, channel ->
            channel.acceptPcm(batch.channels[i], count)
            channel.drain(out)
        }
        poolNextPcm = pcmEnd
        return out
    }

    fun reset() {
        check(!closed)
        frontend?.close()
        frontend = null
        channels = emptyArray()
        source = null
        next = null
        poolEpoch = null
        poolNextPcm = 0
    }

    /**
     * Drain modem decisions supported by existing channel PCM only; no RF/filter tail is invented.
     */
    fun finish(): List<PacketOutput> {
        check(!closed)
        val out = ArrayList<PacketOutput>()
        channels.forEach { it.finish(out) }
        out.add(PacketOutput.End)
        close()
        return out
    }

    override fun close() {
        frontend?.close()
        frontend = null
        channels = emptyArray()
        source = null
        next = null
        poolEpoch = null
        poolNextPcm = 0
        closed = true
    }
}
