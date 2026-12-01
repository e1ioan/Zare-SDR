package dev.carpathian.sdr

internal object M17Speech {
    init {
        System.loadLibrary("sdr_m17_speech")
    }

    external fun open(high: Boolean): Long

    external fun decode(handle: Long, bits: ByteArray, pcm: ShortArray)

    external fun close(handle: Long)
}
