// SPDX-License-Identifier: GPL-3.0-or-later
package dev.carpathian.sdr.core.decoders.robot36;

/**
 * Receive-only VIS and physical line timing. No image storage, output audio or
 * decoder history.
 */
public final class SignalIdSstv {
  public interface Listener {
    void hit(String mode, long sample64k);
  }
  private static final int RATE = 16000;
  private final VisToneProbe vis = new VisToneProbe(RATE);
  private final Mode[][] modes = Decoder.airModes(RATE);
  private final Listener listener;
  private final float[] pcm = new float[16], ring = new float[64];
  private int decimate, used, ms, label, run,
      leaderEnd = -10000, breakEnd = -10000, due = -1, headerStart;
  private double sum, dc;
  private Mode mode;
  private long last = -1;
  private int matched;
  public SignalIdSstv(Listener listener) { this.listener = listener; }
  public void push(float value) {
    dc += (value - dc) * .003;
    sum += value - dc;
    if (++decimate < 4)
      return;
    decimate = 0;
    pcm[used++] = (float)(sum * .25);
    sum = 0;
    if (used != 16)
      return;
    used = 0;
    vis.append(pcm, 0);
    System.arraycopy(pcm, 0, ring, (ms % 4) * 16, 16);
    ++ms;
    int tone = tone();
    if (tone == label)
      ++run;
    else {
      int end = ms - 1;
      // A four-ms spectral window can leave unclassified windows at each
      // transition.
      if (label == 1 && run >= 205 && run <= 380) {
        if (end - breakEnd >= 245 && end - breakEnd <= 350) {
          headerStart = end;
          due = end + 325;
        }
        leaderEnd = end;
      }
      if (label == 2 && run >= 3 && run <= 18 && end - leaderEnd >= 5 &&
          end - leaderEnd <= 26 && vis.leaderScore((long)end * 16) > .6)
        breakEnd = end;
      if (mode != null && label == 2 && run >= 2 && run <= 33) {
        long tick = (long)(end - run) * 16;
        long delta = tick - last;
        double period = mode.getScanLineSamples();
        if (last >= 0 &&
            Math.abs(delta - period) < Math.max(40, period * .014)) {
          if (++matched >= 2)
            listener.hit(mode.getName(), (tick + 16) * 4);
        } else
          matched = 0;
        last = tick;
      }
      label = tone;
      run = 1;
    }
    if (ms == due) {
      int code =
          vis.search((headerStart - 6L) * 16, (headerStart + 7L) * 16, 0);
      mode = null;
      last = -1;
      matched = 0;
      for (Mode[] group : modes)
        for (Mode m : group)
          if (m.getVISCode() == code)
            mode = m;
    }
  }
  // Least-squares sinusoid recurrence over four ms; VIS symbols themselves are
  // checked by VisToneProbe.
  private int tone() {
    if (ms < 4)
      return 0;
    double xy = 0, xx = 0, yy = 0;
    int start = (ms % 4) * 16;
    for (int i = 1; i < 63; ++i) {
      double x = ring[(start + i) & 63],
             y = (ring[(start + i - 1) & 63] + ring[(start + i + 1) & 63]) * .5;
      xx += x * x;
      xy += x * y;
      yy += y * y;
    }
    if (xx < 1e-8 || yy <= 0 || xy * xy < .97 * xx * yy)
      return 0;
    double f =
        Math.acos(Math.max(-1., Math.min(1., xy / xx))) * RATE / (2 * Math.PI);
    return Math.abs(f - 1900) < 85 ? 1 : Math.abs(f - 1200) < 60 ? 2 : 0;
  }
}
