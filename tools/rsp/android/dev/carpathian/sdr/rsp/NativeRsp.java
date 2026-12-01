// SPDX-License-Identifier: GPL-3.0-or-later
package dev.carpathian.sdr.rsp;

import java.io.IOException;

/** Isolated probe ABI 1. No Zare receiver, decoder, recording or service dependency. */
public final class NativeRsp {
    static { System.loadLibrary("zare_rsp_probe"); }
    private NativeRsp() {}
    public static native long create() throws IOException;
    public static native void open(long ticket, int grantedFd, int profile, int hardwareRate,
            long centerHz, int lnaState, int ifGainReductionDb) throws IOException;
    public static native void uploadFirmware(long ticket, int grantedFd, int profile) throws IOException;
    public static native int read(long ticket, byte[] cs16le, long[] metadata) throws IOException;
    public static native void configure(long ticket, int rate, long hz, int lna, int ifReduction) throws IOException;
    public static native int preview(long ticket, byte[] cs16le, int count, int flags, float[] pcm50k, float[] spectrum) throws IOException;
    public static native void cancel(long ticket);
    public static native void close(long ticket, long[] finalMetadata) throws IOException;
}
