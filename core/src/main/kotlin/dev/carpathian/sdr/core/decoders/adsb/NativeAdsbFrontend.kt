package dev.carpathian.sdr.core.decoders.adsb

import dev.carpathian.sdr.core.decoders.IqClock

/**
 * The callback MUST return the existing parser's acceptance immediately; the detector uses it to
 * choose the next phase/cursor. Worker-confined, no UI calls.
 */
typealias AdsbFrontendFactory = (IqClock, Long, (ByteArray, Long, Long) -> Boolean) -> AdsbFrontend?

interface AdsbFrontend : AutoCloseable {
    /** Return new preamble-phase candidates considered by this call. */
    fun process(iq: ByteArray, count: Int): Long

    fun finish(): Long
}

class NativeAdsbFrontend
internal constructor(
    source: IqClock,
    first: Long,
    scannerFirst: Long,
    private val onCandidate: (ByteArray, Long, Long) -> Boolean,
) : AdsbFrontend {
    constructor(
        source: IqClock,
        first: Long,
        onCandidate: (ByteArray, Long, Long) -> Boolean,
    ) : this(source, first, if (AdsbIqEngine.converted(source)) 0L else first, onCandidate)

    private var handle: Long
    private val rawEligible = AdsbIqEngine.accepts(source.sampleRate, source.hardwareCenterHz)

    init {
        require(AdsbIqEngine.fits(source) && first >= 0 && first <= (1L shl 50))
        System.loadLibrary("sdr_adsb")
        handle = create(source.sampleRate, first, scannerFirst, source.hardwareCenterHz)
        check(handle != 0L) { "Cannot create native ADS-B frontend" }
    }

    @Suppress("unused") // Called synchronously by JNI on this same IQ worker.
    private fun accept(bytes: ByteArray, preamble: Long, observed: Long) =
        onCandidate(bytes, preamble, observed)

    override fun process(iq: ByteArray, count: Int): Long {
        check(handle != 0L)
        require(rawEligible && count in 1..32768 && count <= iq.size / 2)
        return processNative(handle, iq, count)
    }

    internal fun processMagnitudes(magnitudes: DoubleArray, countComplex: Int): Long {
        check(handle != 0L)
        return processMagnitudeNative(handle, magnitudes, countComplex)
    }

    override fun finish(): Long {
        check(handle != 0L)
        return finishNative(handle)
    }

    override fun close() {
        if (handle != 0L) {
            destroy(handle)
            handle = 0
        }
    }

    private external fun create(rate: Int, first: Long, scannerFirst: Long, center: Long): Long

    private external fun processNative(handle: Long, iq: ByteArray, count: Int): Long

    private external fun processMagnitudeNative(handle: Long, magnitudes: DoubleArray, count: Int): Long

    private external fun finishNative(handle: Long): Long

    private external fun destroy(handle: Long)

}
