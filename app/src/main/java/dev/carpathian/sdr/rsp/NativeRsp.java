// SPDX-License-Identifier: GPL-3.0-or-later
package dev.carpathian.sdr.rsp;

import java.io.IOException;

/** Probe ABI 1. At length 33, slots 27–32 report Auto IF. At length 34, slot 33 reports
 * the last successfully programmed nominal tuner bandwidth in Hz, or zero before startup. */
public final class NativeRsp {
    static { System.loadLibrary("zare_rsp_probe"); }
    private NativeRsp() {}
    public static native long create() throws IOException;
    public static native void open(long ticket, int grantedFd, int profile, int hardwareRate,
            long centerHz, int lnaState, int ifGainReductionDb) throws IOException;
    public static native void openWithAutoIf(long ticket, int grantedFd, int profile, int hardwareRate,
            long centerHz, int lnaState, int ifGainReductionDb, boolean autoIf) throws IOException;
    /** Qualified FM tuple only. Subsequent configure calls on this handle retain the FM guard. */
    public static native void openFm(long ticket, int grantedFd, int profile, int hardwareRate,
            long centerHz, int lnaState, int ifGainReductionDb, boolean biasT) throws IOException;
    public static native void uploadFirmware(long ticket, int grantedFd, int profile) throws IOException;
    public static native int read(long ticket, byte[] cs16le, long[] metadata) throws IOException;
    public static native void configure(long ticket, int rate, long hz, int lna, int ifReduction) throws IOException;
    public static native void configureWithAutoIf(long ticket, int rate, long hz, int lna, int ifReduction,
            boolean autoIf) throws IOException;
    public static native int preview(long ticket, byte[] cs16le, int count, int flags, float[] pcm50k, float[] spectrum) throws IOException;
    public static native void cancel(long ticket);
    public static native void close(long ticket, long[] finalMetadata) throws IOException;
}
