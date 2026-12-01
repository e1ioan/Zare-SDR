package dev.carpathian.sdr.core.decoders.rds

/**
 * Standalone live/recorded-MPX decoding path. 256 kHz is the actual discriminator sample rate;
 * never pass 64 kHz audio or relabel CU8 IQ as MPX. The converter's group delay (40/256000 seconds)
 * is excluded from sample-time.
 */
class RdsMpxPipeline(private val emit: (RdsEvent) -> Unit) : AutoCloseable {
    private val decoder = RdsMpxDecoder { event, _ -> emit(event) }

    internal fun observeGroups(observer: (Long) -> Unit) = decoder.observeGroups(observer)

    private val converter = RdsMpxResampler { data, first, count ->
        decoder.accept(data, first, count)
    }
    val metrics: RdsFrontendMetrics
        get() = decoder.metrics

    val receivedMpxSamples: Long
        get() = converter.receivedSamples

    private var started = false
    private var ended = false
    private var initialSourceSample = 0L
    private var closed = false

    fun start(
        sourceId: String,
        segmentId: String,
        firstSourceSample: Long,
        inputSampleRate: Int = 256000,
    ) {
        check(!closed)
        require(inputSampleRate == RdsMpxResampler.INPUT_RATE && firstSourceSample >= 0)
        initialSourceSample = firstSourceSample
        converter.reset()
        decoder.start(MpxOrigin(sourceId, segmentId, 0, 171000), RdsSourceClock(firstSourceSample))
        started = true
        ended = false
    }

    fun accept(samples: FloatArray, firstSourceSample: Long, length: Int = samples.size) {
        check(!closed && started && !ended)
        require(firstSourceSample >= initialSourceSample)
        if (converter.receivedSamples == 0L)
            require(firstSourceSample == initialSourceSample) {
                "First MPX block must match source origin"
            }
        converter.accept(samples, firstSourceSample, length)
    }

    /** A true source loss/retune is a new source segment; never join both sides. */
    fun gap(reason: String) {
        check(!closed && started && !ended)
        decoder.gap(reason)
        converter.reset()
        // The next input needs a new segment/start so the original clock cannot drift.
        started = false
    }

    fun endOfInput() {
        check(!closed && started)
        if (!ended) {
            ended = true
            converter.finish()
            decoder.endOfInput()
        }
    }

    override fun close() {
        if (!closed) {
            closed = true
            decoder.close()
        }
    }
}
