// SPDX-License-Identifier: GPL-3.0-or-later
package dev.carpathian.sdr.core.decoders.robot36;

/**
 * Bounded PCM-domain verification of VIS tones when instantaneous phase is noisy.
 * This retains real input only. It neither synthesizes a header nor repairs VIS bits.
 */
final class VisToneProbe {
    private final float[] pcm;
    private final int rate;
    private long through;
    private boolean realAudio = true;
    private double lastScore;
    long visBeginTick;

    VisToneProbe(int rate) {
        this.rate = rate;
        pcm = new float[Integer.highestOneBit(2 * rate - 1) << 1];
    }

    void append(float[] input, int select) {
        if (select == 4) {
            // Complex-IQ input is not real audio. Keep its existing phase-only VIS path.
            realAudio = false;
            return;
        }
        int channels = select > 0 ? 2 : 1;
        for (int n = 0; n < input.length / channels; n++) {
            float value = select == 1 ? input[2 * n] : select == 2 ? input[2 * n + 1] :
                select == 3 ? (input[2 * n] + input[2 * n + 1]) * .5f : input[n];
            pcm[(int) (through++ & (pcm.length - 1))] = value;
        }
    }

    private double power(long first, int count, double frequency) {
        double coefficient = 2 * Math.cos(2 * Math.PI * frequency / rate);
        double a = 0, b = 0;
        for (int n = 0; n < count; n++) {
            double value = pcm[(int) ((first + n) & (pcm.length - 1))] + coefficient * a - b;
            b = a;
            a = value;
        }
        return Math.max(0, a * a + b * b - coefficient * a * b);
    }

    private double energy(long first, int count) {
        if (!realAudio || first < Math.max(0, through - pcm.length) || first + count > through)
            return 0;
        double result = 0;
        for (int n = 0; n < count; n++) {
            double value = pcm[(int) ((first + n) & (pcm.length - 1))];
            result += value * value;
        }
        return result;
    }

    private double coherence(long first, int count, double frequency) {
        double energy = energy(first, count);
        return energy > 0 ? 2 * power(first, count, frequency) / (count * energy) : 0;
    }

    /** Prefer a break actually preceded by a leader over noise pulses inside VIS. */
    double leaderScore(long breakEnd) {
        double best = 0;
        for (int offset = -50; offset <= 50; offset += 25)
            best = Math.max(best, coherence(breakEnd - Math.round(.070 * rate),
                (int) Math.round(.032 * rate), 1900 + offset));
        return best;
    }

    /** Robot's stop bit and first sync are contiguous 1200 Hz: locate the actual porch. */
    long robotSyncEnd(long visBegin, double offset) {
        int before = (int) Math.round(.006 * rate), after = (int) Math.round(.003 * rate);
        long best = -1;
        double score = 0;
        for (long tick = visBegin + Math.round(.285 * rate);
             tick <= visBegin + Math.round(.325 * rate); tick += Math.max(1, rate / 16000)) {
            double a = coherence(tick - before, before, 1200 + offset);
            double b = coherence(tick, after, 1500 + offset);
            if (a >= .35 && b >= .2 && .6 * a + .4 * b > score) {
                score = .6 * a + .4 * b;
                best = tick;
            }
        }
        return best;
    }

    int search(long minimum, long maximum, double offset) {
        double best = -1;
        int result = -1;
        for (long begin = minimum; begin <= maximum; begin += Math.max(1, rate / 1000)) {
            int code = decode(begin, offset);
            if (code >= 0 && lastScore > best) {
                best = lastScore;
                result = code;
                visBeginTick = begin;
            }
        }
        return result;
    }

    int decode(long begin, double offset) {
        lastScore = 0;
        int bitSamples = (int) Math.round(.03 * rate);
        int margin = (int) Math.round(.007 * rate), count = (int) Math.round(.016 * rate);
        if (!realAudio || begin + margin < Math.max(0, through - pcm.length) ||
            begin + 10L * bitSamples > through) return -1;
        int code = 0;
        for (int bit = 0; bit < 10; bit++) {
            long first = begin + bit * (long) bitSamples + margin;
            double energy = energy(first, count);
            if (energy <= 0) return -1;
            double p0 = power(first, count, 1100 + offset);
            double p1 = power(first, count, 1200 + offset);
            double p2 = power(first, count, 1300 + offset);
            int tone = p0 > p1 && p0 > p2 ? 0 : p1 > p2 ? 1 : 2;
            double best = tone == 0 ? p0 : tone == 1 ? p1 : p2;
            double second = tone == 0 ? Math.max(p1, p2) :
                tone == 1 ? Math.max(p0, p2) : Math.max(p0, p1);
            // Every symbol must be a substantial tone with an unambiguous winner.
            if (2 * best < .2 * count * energy || best < 3 * second) return -1;
            lastScore += 2 * best / (count * energy);
            if (bit == 0 || bit == 9) {
                if (tone != 1) return -1;
            } else {
                if (tone == 1) return -1;
                if (tone == 0) code |= 1 << (bit - 1);
            }
        }
        return (Integer.bitCount(code) & 1) == 0 ? code & 127 : -1;
    }
}
