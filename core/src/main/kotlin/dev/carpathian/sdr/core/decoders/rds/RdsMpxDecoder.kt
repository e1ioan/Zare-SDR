package dev.carpathian.sdr.core.decoders.rds

/** Bounded, read-only worker diagnostics; counts belong to the current segment. */
data class RdsFrontendMetrics(
    val bits: Long,
    val acquisitions: Long,
    val rejectedWindows: Long,
    val narrowbandLevelDb: Float?,
)

/**
 * Synchronous 171 kHz MPX frontend and group decoder. All calls on one decoder worker. Input float
 * samples are borrowed for the call; no user callback should perform IO.
 */
class RdsMpxDecoder(private val emit: (RdsEvent, Long?) -> Unit) : AutoCloseable {
    private var lastRecoveredSample: Long? = null
    val metrics: RdsFrontendMetrics
        get() =
            RdsFrontendMetrics(
                frontend.recoveredBits,
                frontend.synchronizationAttempts,
                frontend.rejectedWindows,
                frontend.narrowbandLevelDb,
            )

    private var clock: RdsSourceClock? = null
    private val bits = RdsBitstreamEngine { event ->
        val tick = event.provenance().recoveredMpxSample
        val provenance =
            event.provenance().let { p ->
                clock?.let { mapping ->
                    p.copy(
                        sourceSampleIndex = tick?.let(mapping::sourceAt),
                        sourceSampleRate = mapping.inputRate,
                    )
                } ?: p
            }
        val mappedEvent =
            when (event) {
                is RdsEvent.Station -> event.copy(provenance = provenance)
                is RdsEvent.Status -> event.copy(provenance = provenance)
            }
        emit(mappedEvent, tick)
    }

    internal fun observeGroups(observer: ((Long) -> Unit)?) {
        bits.validatedGroupAt =
            observer?.let { receive -> { tick -> clock?.sourceAt(tick)?.let(receive) } }
    }

    private val frontend = RdsMpxFrontend { bit, sample ->
        lastRecoveredSample = sample
        bits.bitTimed(bit, sample)
    }
    private var origin: MpxOrigin? = null
    private var hasAcceptedSamples = false
    private var explicitGap = false
    private var ended = false
    private var closed = false

    /** sourceClock maps segment-relative 171 kHz MPX timestamps to real 256 kHz ticks. */
    fun start(metadata: MpxOrigin, sourceClock: RdsSourceClock? = null) {
        check(!closed)
        if (sourceClock != null)
            require(metadata.firstSample == 0L) {
                "Clock-mapped MPX must begin at local sample zero"
            }
        frontend.reset()
        lastRecoveredSample = null
        origin = metadata
        ended = false
        hasAcceptedSamples = false
        explicitGap = false
        clock = sourceClock
        bits.start(metadata)
    }

    fun accept(samples: FloatArray, firstSample: Long, length: Int = samples.size) {
        check(!closed && !ended && origin != null)
        require(firstSample == origin!!.firstSample || hasAcceptedSamples || explicitGap) {
            "First MPX block must match origin firstSample"
        }
        frontend.accept(samples, length, firstSample)
        if (length > 0) {
            hasAcceptedSamples = true
            explicitGap = false
        }
    }

    fun gap(reason: String) {
        check(!closed && origin != null && !ended)
        bits.gap(reason)
        frontend.reset()
        lastRecoveredSample = null
        hasAcceptedSamples = false
        explicitGap = true
    }

    fun endOfInput() {
        check(!closed && origin != null)
        if (!ended) {
            ended = true
            frontend.finish()
            bits.endOfInput()
        }
    }

    override fun close() {
        if (!closed) {
            closed = true
            origin = null
            clock = null
            frontend.reset()
            bits.close()
        }
    }

    private fun RdsEvent.provenance() =
        when (this) {
            is RdsEvent.Station -> provenance
            is RdsEvent.Status -> provenance
        }
}
