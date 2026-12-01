package dev.carpathian.sdr.core

/** Acquisition encoding boundary. Source capabilities and consumer plans own rate limits. */
enum class ReceiverInput(val format: SampleFormat, val maxComplexSamples: Int) {
    CU8(SampleFormat.CU8, 16384),
    WP1_CS16(SampleFormat.CS16_LE, 16384),
    CF32(SampleFormat.CF32_LE, 16384);

    companion object {
        fun from(source: SdrSource) =
            entries.first { it.format == source.capabilities.sampleFormat }
    }

    fun validate(config: RadioConfig, actual: SampleFormat) {
        require(actual == format) {
            "Receiver input $name cannot consume $actual at ${config.sampleRate} samples/s"
        }
    }
}
