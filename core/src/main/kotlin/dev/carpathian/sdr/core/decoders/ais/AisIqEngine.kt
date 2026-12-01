package dev.carpathian.sdr.core.decoders.ais

import dev.carpathian.sdr.core.ProcessingRates

import dev.carpathian.sdr.core.IqRatePlan
import dev.carpathian.sdr.core.PooledRateClock
import kotlin.math.*

enum class AisChannel(val frequencyHz: Long, val nmea: String) {
    A(161_975_000, "A"),
    B(162_025_000, "B"),
}

/** IQ source clock, not PCM PacketClock/v3. Indices count COMPLEX samples. */
data class AisIqSource(
    val sourceId: String,
    val segmentId: String,
    val sampleRate: Int,
    val hardwareCenterHz: Long,
    val sampleZeroUtcMillis: Long? = null,
) {
    init {
        require(
            sourceId.isNotBlank() &&
                sourceId.length <= 128 &&
                segmentId.isNotBlank() &&
                segmentId.length <= 128
        )
        require(ProcessingRates.coarse(sampleRate))
        require(hardwareCenterHz in 161_990_000..162_010_000) {
            "Both channels must fit the declared 128 kHz frontend passband"
        }
    }

    fun utcMillis(sample: Long): Long? =
        sampleZeroUtcMillis?.let {
            Math.addExact(
                it,
                Math.addExact(
                    Math.multiplyExact(sample / sampleRate, 1000),
                    sample % sampleRate * 1000 / sampleRate,
                ),
            )
        }
}

sealed interface AisEvent {
    data class Gap(val previous: AisIqSource?, val next: AisIqSource?, val reason: String) :
        AisEvent

    data class Message(
        val source: AisIqSource,
        val channel: AisChannel,
        val observedSample: Long,
        val signalSampleTwice: Long,
        val message: AisMessage,
        val report: AisReport,
    ) : AisEvent {
        /**
         * Twice the original source tick, corrected for FIXED FIR and discriminator delay. It is an
         * observation of the closing flag, not a hardware burst timestamp.
         */
        val signalSample: Double
            get() = signalSampleTwice / 2.0

        val receptionUtcMillis: Long?
            get() = source.utcMillis(signalSampleTwice / 2)

        val channelOffsetHz: Long
            get() = channel.frequencyHz - source.hardwareCenterHz
    }

    data class End(val source: AisIqSource?, val nextSample: Long?) : AisEvent
}

/** Owned dual-channel IQ decoder using one shared normalized native frontend. */
data class AisDemodulatedBatch(
    val levels: Array<BooleanArray>,
    val offsets: Array<IntArray>,
    val counts: IntArray,
    val recovered: ByteArray = ByteArray(AisRecoveryTransfer.BYTES),
)

interface AisDemodulator : AutoCloseable {
    fun process(iq: ByteArray, count: Int): AisDemodulatedBatch

    fun finishRecovery(): ByteArray? = null
}

class AisIqEngine(private val frontendFactory: ((AisIqSource) -> AisDemodulator?)? = null) :
    AutoCloseable {
    private var levelOrigin = 0L
    private var frontend: AisDemodulator? = null
    var crcFailures = 0L
        private set

    private var source: AisIqSource? = null
    private var next: Long? = null
    private var closed = false
    private var externalLevels = false
    private var channels = emptyArray<Channel>()
    private var output: MutableList<AisEvent>? = null

    private val recent = Array(2) { ArrayDeque<AisEvent.Message>() }

    private fun publishUnique(event: AisEvent.Message) {
        val history = recent[event.channel.ordinal]
        if (
            history.any {
                it.message.copyWire().contentEquals(event.message.copyWire()) &&
                    kotlin.math.abs(it.signalSampleTwice - event.signalSampleTwice) <=
                        event.source.sampleRate / 100
            }
        )
            return
        history.addLast(event)
        while (history.size > 16) history.removeFirst()
        output!!.add(event)
    }

    /** Called only after the native pool worker has detached and its accepted output drained. */
    fun recoveryTail(bytes: ByteArray): List<AisEvent> {
        val metadata = source ?: return emptyList()
        val result = ArrayList<AisEvent>()
        output = result
        try {
            for (event in
                AisRecoveryTransfer.messages(
                    bytes,
                    metadata,
                    if (externalLevels) 0 else levelOrigin,
                    next ?: levelOrigin,
                )) publishUnique(event)
        } finally {
            output = null
        }
        return result
    }

    fun finishRecovery(): List<AisEvent> =
        frontend?.finishRecovery()?.let(::recoveryTail) ?: emptyList()

    private inner class Channel(val kind: AisChannel, val metadata: AisIqSource, coarseDelay: Int) {
        private var tick = 0L
        private var lastLevel = false
        private var latest: ByteArray? = null
        private var latestAt = -1L
        // Coarse FIR delay in source ticks, channel FIR delay at 128k, then half
        // a discriminator interval at 32k. No estimated integer-rate relabelling.
        private val delayTwice =
            2L * coarseDelay + 128L * (metadata.sampleRate / 128000) + metadata.sampleRate / 32000

        private inner class Clock(initial: Double) {
            private var phase = initial
            private var previous = false
            private var ready = false
            private val hdlc = AisHdlc { msg ->
                val bytes = msg.copyWire()
                if (
                    latestAt < 0 ||
                        tick - latestAt > metadata.sampleRate / 4800 ||
                        latest?.contentEquals(bytes) != true
                ) {
                    latestAt = tick
                    latest = bytes
                    val corrected =
                        if (!IqRatePlan.integerDecimable(metadata.sampleRate, 128000)) {
                            // 188 source ticks + 32 at 256 kHz + 64 at 128 kHz + half a 32 kHz
                            // tick.
                            PooledRateClock(metadata.sampleRate, 32000)
                                .correctedTwice(tick, levelOrigin, 164)
                        } else Math.subtractExact(Math.multiplyExact(tick, 2), delayTwice)
                    if (corrected >= 0)
                        publishUnique(
                            AisEvent.Message(
                                metadata,
                                kind,
                                tick,
                                corrected,
                                msg,
                                AisParser.parse(msg),
                            )
                        )
                }
            }

            init {
                hdlc.onCrcFailure = { crcFailures++ }
            }

            fun push(level: Boolean, transition: Boolean) {
                if (transition) {
                    val error = if (phase > .5) phase - 1 else phase
                    phase -= error * .10
                }
                val before = phase
                phase += 9600.0 / 32000
                if (before < .5 && phase >= .5) {
                    if (ready) hdlc.bit(level == previous)
                    previous = level
                    ready = true
                }
                if (phase >= 1) phase -= 1
            }
        }

        private val clocks = Array(8) { Clock(it / 8.0) }

        fun pushLevel(level: Boolean, firstTick: Long) {
            val transition = level != lastLevel
            lastLevel = level
            tick = firstTick
            for (clock in clocks) clock.push(level, transition)
        }
    }

    fun process(
        iq: ByteArray,
        countComplex: Int,
        firstSample: Long,
        metadata: AisIqSource,
        discontinuity: String? = null,
    ): List<AisEvent> {
        validate(iq, countComplex, firstSample, metadata)
        check(!closed)
        val result = ArrayList<AisEvent>()
        output = result
        try {
            if (
                externalLevels || source != metadata || next != firstSample || discontinuity != null
            ) {
                levelOrigin = firstSample
                beginSegment(result, metadata, discontinuity, fromLevels = false)
            }
            val native = checkNotNull(frontend).process(iq, countComplex)
            pushLevels(native, firstSample)
            for (event in
                AisRecoveryTransfer.messages(
                    native.recovered,
                    metadata,
                    levelOrigin,
                    firstSample + countComplex,
                )) publishUnique(event)
            next = firstSample + countComplex
        } finally {
            output = null
        }
        return result.toList()
    }

    /**
     * Consume owned 32 kHz discriminator signs on both channels. Offsets are original complex ticks
     * relative to this input block. A zero-level block still advances time.
     */
    fun processDemodulated(
        batch: AisDemodulatedBatch,
        countComplex: Int,
        firstSample: Long,
        metadata: AisIqSource,
    ): List<AisEvent> {
        check(!closed)
        validateRange(countComplex, firstSample, metadata)
        val count = batch.counts.firstOrNull() ?: -1
        val restart = !externalLevels || source != metadata || next != firstSample
        val elapsed = if (restart) 0L else firstSample - levelOrigin
        val rateClock = PooledRateClock(metadata.sampleRate, 32000)
        val rational = !IqRatePlan.integerDecimable(metadata.sampleRate, 128000)
        val stride = metadata.sampleRate / 32000
        val emitted = if (rational) maxOf(1, rateClock.through(elapsed)) else 0L
        val validCount =
            if (rational)
                count.toLong() == maxOf(1, rateClock.through(elapsed + countComplex)) - emitted
            else count in 0..((countComplex + stride - 1) / stride)
        require(
            validCount &&
                batch.counts.size == 2 &&
                batch.counts[1] == count &&
                batch.levels.size == 2 &&
                batch.offsets.size == 2
        )
        for (c in 0..1) require(batch.levels[c].size >= count && batch.offsets[c].size >= count)
        var previous = 0
        for (i in 0 until count) {
            val offset = batch.offsets[0][i]
            require(offset in 0 until countComplex && batch.offsets[1][i] == offset)
            if (rational) require(offset == rateClock.offset(emitted + i + 1, elapsed))
            else require(i == 0 || offset == previous + stride)
            previous = offset
        }
        val result = ArrayList<AisEvent>()
        output = result
        try {
            if (restart) {
                levelOrigin = firstSample
                beginSegment(result, metadata, null, fromLevels = true)
            }
            pushLevels(batch, firstSample)
            for (event in
                AisRecoveryTransfer.messages(
                    batch.recovered,
                    metadata,
                    0,
                    firstSample + countComplex,
                )) publishUnique(event)
            next = firstSample + countComplex
        } finally {
            output = null
        }
        return result
    }

    private fun pushLevels(batch: AisDemodulatedBatch, firstSample: Long) {
        check(batch.counts.size == 2 && batch.levels.size == 2 && batch.offsets.size == 2)
        check(batch.counts[0] == batch.counts[1])
        for (i in 0 until batch.counts[0]) for (c in 0..1) {
            channels[c].pushLevel(batch.levels[c][i], firstSample + batch.offsets[c][i])
        }
    }

    private fun beginSegment(
        result: MutableList<AisEvent>,
        metadata: AisIqSource,
        discontinuity: String?,
        fromLevels: Boolean,
    ) {
        result.add(
            AisEvent.Gap(
                source,
                metadata,
                discontinuity?.take(200) ?: "Source/segment/clock changed",
            )
        )
        source = metadata
        externalLevels = fromLevels
        val factor = metadata.sampleRate / 128000
        val length = 32 * factor + 1
        frontend?.close()
        frontend =
            if (fromLevels) null
            else frontendFactory?.invoke(metadata) ?: NativeAisFrontend(metadata)
        recent.forEach { it.clear() }
        channels = Array(2) { Channel(AisChannel.entries[it], metadata, (length - 1) / 2) }
    }

    fun reset(reason: String): AisEvent.Gap {
        check(!closed)
        val e = AisEvent.Gap(source, null, reason.take(200))
        frontend?.close()
        frontend = null
        source = null
        next = null
        channels = emptyArray()
        return e
    }

    fun finish(): AisEvent.End {
        check(!closed)
        closed = true
        frontend?.close()
        frontend = null
        channels = emptyArray()
        return AisEvent.End(source, next)
    }

    override fun close() {
        closed = true
        frontend?.close()
        frontend = null
        channels = emptyArray()
        output = null
    }

    companion object {
        const val MAX_COMPLEX_SAMPLES = 16384
        const val MAX_LEVELS_PER_CHANNEL = MAX_COMPLEX_SAMPLES / 32

        fun acceptsPool(rate: Int, center: Long) =
            (ProcessingRates.coarse(rate)) && center in 161_990_000..162_010_000

        fun validate(iq: ByteArray, countComplex: Int, first: Long, source: AisIqSource) {
            require(
                dev.carpathian.sdr.core.IqRatePlan.integerDecimable(source.sampleRate, 128000) &&
                    ProcessingRates.coarse(source.sampleRate) &&
                    ProcessingRates.fitsRawBlock(source.sampleRate)
            )
            require(countComplex <= iq.size / 2)
            validateRange(countComplex, first, source)
        }

        private fun validateRange(countComplex: Int, first: Long, source: AisIqSource) {
            require(countComplex in 1..MAX_COMPLEX_SAMPLES)
            require(first >= 0 && first <= Long.MAX_VALUE / 2 - countComplex) {
                "Source tick arithmetic overflow"
            }
            source.utcMillis(first + countComplex)
        }
    }
}
