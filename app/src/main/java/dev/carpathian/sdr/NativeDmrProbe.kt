package dev.carpathian.sdr

/** Headless qualification only. No service, audio output, UI or saved setting ownership. */
object NativeDmrProbe {
    init {
        System.loadLibrary("sdr_dmr")
    }

    /** Borrowed descriptors: original mono S16LE 48kHz input; two S16LE 8kHz outputs. */
    external fun run(inputFd: Int, slot1Fd: Int, slot2Fd: Int): String
}
