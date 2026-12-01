package dev.carpathian.sdr.core

/**
 * One backend instance per acquisition. stream blocks on its owner thread. Samples are borrowed
 * until the callback returns: retain only an explicit copy. close is idempotent and must promptly
 * cancel connect/read without joining a worker. Tune/gain commands run on the acquisition thread;
 * close may run on any thread.
 */
interface SdrSource : AutoCloseable {
    val capabilities: Capabilities
    val digitalAgcOffRequested: Boolean
        get() = false

    fun validateConfig(config: RadioConfig) {
        capabilities.validate(config)
    }

    fun stream(config: RadioConfig, listener: Listener)

    /**
     * Fresh unopened instance of this same device/endpoint, or null when reopening is unsupported.
     * Caller must close/drain the old acquisition before streaming it. Never requests permission.
     */
    fun freshSource(): SdrSource? = null

    fun tune(frequencyHz: Long)

    fun setGain(index: Int?) {
        throw UnsupportedOperationException("Source has no gain control")
    }

    /** Applied by the acquisition owner. Null requests automatic gain. */
    fun setControl(id: String, value: Int?) {
        val caps = capabilities
        require(id == caps.gainControlId && caps.gain is GainCapabilities.Indexed) {
            "Source has no writable control $id"
        }
        caps.gain.validate(value)
        setGain(value)
    }

    interface Listener {
        fun onReady(description: String)

        /** Compatibility entry point: count is BYTES, CU8 only, not complex samples. */
        fun onIq(interleavedU8: ByteArray, count: Int)

        /** Typed backend path. Legacy listeners never silently reinterpret another format. */
        fun onBlock(block: BorrowedIqBlock) {
            require(block.format == SampleFormat.CU8) {
                "Legacy listener requires CU8; received ${block.format}"
            }
            onIq(block.bytes, block.byteCount)
        }
    }
}

enum class SampleFormat(val bytesPerComplex: Int) {
    CU8(2),
    CS16_LE(4),
    CF32_LE(8),
}

enum class SourceKind {
    LIVE,
    REPLAY,
    SYNTHETIC,
}

sealed interface GainCapabilities {
    fun validate(index: Int?)

    data object None : GainCapabilities {
        override fun validate(index: Int?) {
            require(index == null) { "Source has no programmable gain" }
        }
    }

    /** null count means not discovered yet; never invent gain dB or hardware readback. */
    data class Indexed(val count: Int? = null, val automatic: Boolean = true) : GainCapabilities {
        init {
            require(count == null || count >= 0)
        }

        override fun validate(index: Int?) {
            if (index == null) require(automatic) { "Automatic tuner gain is unavailable" }
            else
                require(index >= 0 && (count == null || index < count)) {
                    "Gain index outside available steps"
                }
        }
    }
}

data class Capabilities(
    val name: String,
    val sampleFormat: SampleFormat = SampleFormat.CU8,
    val sampleRates: Set<Int>,
    val frequencyRangeHz: LongRange = 1L..Long.MAX_VALUE,
    val canRetune: Boolean = false,
    val gain: GainCapabilities = GainCapabilities.None,
    val maxComplexSamplesPerBlock: Int = 16_384,
    val hardwareLossCounter: Boolean = false,
    val kind: SourceKind = SourceKind.LIVE,
    val gainControlId: String = "tuner.gain",
    private val modeOverrides: List<QualifiedMode>? = null,
    /** Stable rate-history identity; display names can change without losing preferences. */
    val ratePreferenceId: String = name,
) {
    val qualifiedModes: List<QualifiedMode> =
        modeOverrides ?: sampleRates.map { QualifiedMode("rate-$it", frequencyRangeHz, it) }
    val gainControl: DeviceControl.IndexedGain? =
        (gain as? GainCapabilities.Indexed)?.let {
            DeviceControl.IndexedGain(gainControlId, "Tuner gain", it)
        }

    fun sampleRatesAt(frequencyHz: Long): List<Int> =
        qualifiedModes
            .filter { frequencyHz in it.frequencyRangeHz }
            .map { it.sampleRate }
            .distinct()
            .sorted()

    fun controls(config: RadioConfig): List<DeviceControl> =
        modeFor(config)
            ?.let { mode -> mode.fixedControls + mode.integerControls + listOfNotNull(gainControl) }
            .orEmpty()

    fun modeFor(config: RadioConfig): QualifiedMode? =
        qualifiedModes.firstOrNull { it.accepts(config) }

    init {
        require(name.isNotBlank() && sampleRates.isNotEmpty() && sampleRates.all { it > 0 })
        require(ratePreferenceId.isNotBlank())
        require(!frequencyRangeHz.isEmpty() && frequencyRangeHz.first > 0)
        require(maxComplexSamplesPerBlock > 0 && qualifiedModes.isNotEmpty())
        require(
            qualifiedModes.all {
                it.sampleRate in sampleRates &&
                    it.frequencyRangeHz.first in frequencyRangeHz &&
                    it.frequencyRangeHz.last in frequencyRangeHz
            }
        )
    }

    fun validate(config: RadioConfig) {
        require(config.frequencyHz in frequencyRangeHz) { "Frequency outside $name tuning range" }
        require(config.sampleRate in sampleRates) {
            "Unsupported $name sample rate: ${config.sampleRate}"
        }
        require(qualifiedModes.any { it.accepts(config) }) {
            "Unsupported $name frequency and sample rate combination"
        }
        if (kind == SourceKind.LIVE)
            gain.validate(config.gainIndex) // replay/synthetic gain is metadata
    }
}

/** Device-neutral request. Backend and processing path each validate their own limits. */
data class RadioConfig(
    val frequencyHz: Long = 100_000_000,
    val sampleRate: Int = DEFAULT_IQ_SAMPLE_RATE,
    val gainIndex: Int? = null,
) {
    init {
        require(frequencyHz > 0) { "Frequency must be positive" }
        require(sampleRate > 0) { "Sample rate must be positive" }
        require(gainIndex == null || gainIndex >= 0)
    }
}

/**
 * Indices count COMPLEX samples from zero for one source session, including input deliberately
 * discarded during retune settling. A known source gap advances the index and carries a reason; no
 * inferred hardware loss or synthetic zero padding. Retune/gain changes do not restart this clock.
 * Storage is never owned by the listener.
 */
data class BorrowedIqBlock(
    val bytes: ByteArray,
    val byteCount: Int,
    val format: SampleFormat,
    val firstComplexSample: Long,
    val discontinuity: String? = null,
    val recordedCenterHz: Long? = null,
) {
    val complexCount: Int
        get() = byteCount / format.bytesPerComplex

    init {
        require(byteCount in 1..bytes.size && byteCount % format.bytesPerComplex == 0) {
            "Incomplete or empty complex sample block"
        }
        require(firstComplexSample >= 0 && firstComplexSample <= Long.MAX_VALUE - complexCount)
        require(discontinuity == null || discontinuity.isNotBlank())
    }

    /** Use only when a consumer must outlive the callback. No implicit conversion. */
    fun ownedCopy(): BorrowedIqBlock = copy(bytes = bytes.copyOf(byteCount))
}

fun formatIqRate(rate: Int): String {
    val value = java.math.BigDecimal.valueOf(rate.toLong(), 6).stripTrailingZeros()
    return "${value.setScale(maxOf(3, value.scale())).toPlainString()} MS/s"
}
