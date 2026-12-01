package dev.carpathian.sdr;

import java.util.function.BooleanSupplier;

/** Exercises the Android JNI boundary with the production pool/DSP and hosted JVM. */
public final class Wp1Native {
    private native long open(int rate, int blockComplex, long center, int mode, int offset,
                             int bandwidth, boolean agc, float squelch);
    private native long configure(long handle, int generation, int mode, int offset, int bandwidth,
                                  boolean agc, float squelch);
    private native boolean push(long handle, byte[] bytes, int count, boolean cs16,
                                long first, long center, int generation, boolean gap);
    private native int readMpx(long handle, int generation, long revision, float[] mpx, long[] metadata);
    private native int readPcm(long handle, int generation, long revision,
                               float[] raw, float[] playback, long[] metadata);
    private native double readSpectrum(long handle, int generation, long sequence,
                                       float[] bins, long[] metadata);
    private native long epoch(long handle, boolean audio);
    private native boolean snapshot(long handle, long[] values);
    private native void close(long handle);

    private static void require(boolean ok, String label) {
        if (!ok) throw new AssertionError(label);
    }

    private static void await(BooleanSupplier ready, String label) throws InterruptedException {
        long deadline = System.nanoTime() + 2_000_000_000L;
        while (!ready.getAsBoolean()) {
            require(System.nanoTime() < deadline, label);
            Thread.sleep(1);
        }
    }

    private void exercise(int rate, int block, boolean cs16) throws InterruptedException {
        final long center = 125_000_000L;
        final int offset = 250_000;
        byte[] iq = new byte[block * (cs16 ? 4 : 2)];
        float[] raw = new float[1024], playback = new float[1024], bins = new float[2048];
        long[] pcmMeta = new long[5], spectrumMeta = new long[4], stats = new long[16];
        long stream = open(rate, block, center, 2, offset, 10000, false, -20f);
        try {
            require(stream != 0, "stream handle");
            long revision = configure(stream, 0, 2, offset, 10000, false, -20f);
            try {
                push(stream, new byte[1], block, cs16, 0, center, 0, false);
                throw new AssertionError("accepted incomplete IQ");
            } catch (IllegalStateException expected) {
                require(expected.getMessage().contains("too small"), "IQ validation");
            }
            long first = 0, pcm = 0;
            int blocks = Math.max(16, rate / (10 * block));
            double energy = 0;
            for (int b = 0; b < blocks; b++) {
                for (int i = 0; i < block; i++) {
                    double time = (first + i) * 2 * Math.PI / rate;
                    double amplitude = 0.06 * (1 + 0.3 * Math.cos(1000 * time));
                    double re = amplitude * Math.cos(offset * time);
                    double im = amplitude * Math.sin(offset * time);
                    if (cs16) {
                        int iv = (int) Math.round(re * 32768), qv = (int) Math.round(im * 32768);
                        iq[4*i] = (byte) iv;
                        iq[4*i+1] = (byte) (iv >> 8);
                        iq[4*i+2] = (byte) qv;
                        iq[4*i+3] = (byte) (qv >> 8);
                    } else {
                        iq[2*i] = (byte) Math.round(127.5 + re * 127.5);
                        iq[2*i+1] = (byte) Math.round(127.5 + im * 127.5);
                    }
                }
                require(push(stream, iq, block, cs16, first, center, 0, false), "published IQ");
                first += block;
                int[] frames = {0};
                await(() -> (frames[0] = readPcm(stream, 0, revision, raw, playback, pcmMeta)) > 0,
                      "PCM output");
                require(pcmMeta[1] == pcm && pcmMeta[2] == revision && pcmMeta[4] == 0,
                        "PCM clock/revision/squelch");
                pcm += frames[0];
                for (int i = 0; i < frames[0]; i++) {
                    require(Float.isFinite(raw[i]) && playback[i] == 0, "raw/squelched separation");
                    energy += raw[i] * raw[i];
                }
            }
            require(energy > 0, "AM modulation produced raw PCM");
            await(() -> readSpectrum(stream, 0, 0, bins, spectrumMeta) > 0, "spectrum output");
            int peak = 0;
            for (int i = 1; i < bins.length; i++) if (bins[i] > bins[peak]) peak = i;
            require(Math.abs(peak - (1024.0 + 2048.0 * offset / rate)) <= 1, "spectrum peak");
            require(spectrumMeta[2] == center && spectrumMeta[3] == epoch(stream, false),
                    "display center/epoch");
            long oldEpoch = pcmMeta[0];
            long nextRevision = configure(stream, 1, 2, offset, 10000, false, -120f);
            long newCenter = center + 1_000_000;
            require(push(stream, iq, block / 2, cs16, first + block, newCenter, 1, true),
                    "short post-retune block");
            await(() -> readPcm(stream, 1, nextRevision, raw, playback, pcmMeta) > 0,
                  "new-generation PCM");
            require(pcmMeta[0] > oldEpoch && pcmMeta[1] == 0 && pcmMeta[2] == nextRevision,
                    "retune resets PCM anchor");
            require(readPcm(stream, 0, revision, raw, playback, pcmMeta) == 0, "stale PCM");
            await(() -> snapshot(stream, stats) && stats[5] == blocks + 1, "snapshot after drain");
            require(stats[2] == blocks + 1 && stats[3] == 0 && stats[6] == 0 && stats[8] == 0 &&
                    stats[12] == 0 && stats[14] == 0 && stats[15] == 0, "no pipeline drops");
            System.out.printf("PASS JNI %s %d S/s, audio/FFT clocks, squelch, retune and short block%n",
                              cs16 ? "CS16" : "CU8", rate);
        } finally {
            close(stream);
        }
    }

    private void exerciseModeChanges() throws InterruptedException {
        int block = 16_384;
        long center = 144_800_000;
        byte[] iq = new byte[2 * block];
        float[] raw = new float[1024], playback = new float[1024];
        long[] metadata = new long[5];
        int[] modes = {1, 3, 4, 2, 0, 1};
        int[] widths = {12_500, 2_800, 2_800, 10_000, 200_000, 25_000};
        long stream = open(1_024_000, block, center, modes[0], 0, widths[0], true, -120f);
        try {
            long priorEpoch = 0;
            for (int i = 0; i < modes.length; i++) {
                long revision = configure(stream, 0, modes[i], 0, widths[i], true, -120f);
                require(push(stream, iq, block, false, (long) i * block, center, 0, false),
                        "publish mode-change IQ");
                int[] count = {0};
                await(() -> (count[0] = readPcm(stream, 0, revision, raw, playback, metadata)) > 0,
                        "mode-change PCM");
                require(count[0] == 1024 && metadata[0] > priorEpoch &&
                        metadata[1] == 0 && metadata[2] == revision,
                        "mode-change clock/revision");
                if (modes[i] == 0) {
                    float[] mpx = new float[4096];
                    long[] stamp = new long[3];
                    require(readMpx(stream, 0, revision, mpx, stamp) == 4096 &&
                            stamp[0] == metadata[0] && stamp[1] == revision && stamp[2] == 0,
                            "WFM MPX clock");
                }
                priorEpoch = metadata[0];
            }
            try {
                configure(stream, 0, 5, 0, 12_500, false, -120f);
                throw new AssertionError("accepted invalid VFO mode");
            } catch (IllegalStateException expected) {
                require(expected.getMessage().contains("mode"), "mode validation");
            }
        } finally {
            close(stream);
        }
        System.out.println("PASS JNI NFM/USB/LSB/AM/WFM mode changes and WFM MPX");
    }

    public static void main(String[] args) throws InterruptedException {
        System.loadLibrary("zare_wp1_jni_test");
        Wp1Native test = new Wp1Native();
        test.exercise(1_024_000, 16_384, false);
        test.exercise(2_048_000, 16_384, false);
        test.exercise(2_000_000, 4_032, true);
        test.exercise(5_120_000, 4_032, true);
        test.exerciseModeChanges();
    }
}
