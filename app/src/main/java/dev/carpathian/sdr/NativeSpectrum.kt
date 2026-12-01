package dev.carpathian.sdr

object NativeSpectrum {
    init {
        System.loadLibrary("sdr_dsp")
    }

    /** Returns effective independent averages, accounting for window overlap. */
    external fun compute(iq: ByteArray, output: FloatArray): Double
}
