// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once
#include "../pool/iq_types.h"
#include "../spectrum.h"
#include <limits>

namespace sdr::signal_id {
// Original-IQ Hann analysis for boxes wider than the 64 kS/s excerpt branch.
// Each result represents one observed 2048-sample window; no interpolation
// across gaps.
class BoxSpectrum {
  const int rate, lo, hi, hop;
  std::array<cf32, FFT_SIZE> input{};
  std::array<std::complex<double>, FFT_SIZE> scratch{};
  std::array<double, FFT_SIZE> power{}, accumulated{}, noiseWork{};
  int used = 0, skip = 0;
  static int bin(double hz, int rate) {
    return std::clamp(int(std::ceil(hz * FFT_SIZE / rate + FFT_SIZE / 2.)), 0,
                      FFT_SIZE);
  }

public:
  std::array<float, 5001> energy{}, noise{};
  int count = 0;
  BoxSpectrum(int r, int64_t delta, int width)
      : rate(r), lo(bin(delta - width * .5, r)), hi(bin(delta + width * .5, r)),
        hop(std::max(FFT_SIZE, r / 1000)) {}
  double stepMs() const { return 1000. * hop / rate; }
  void reset() {
    used = skip = count = 0;
    accumulated.fill(0);
  }
  void push(const cf32 *x, unsigned n) {
    for (unsigned i = 0; i < n; ++i) {
      if (skip) {
        --skip;
        continue;
      }
      input[used++] = x[i];
      if (used != FFT_SIZE)
        continue;
      used = 0;
      skip = hop - FFT_SIZE;
      if (count == int(energy.size()) || hi <= lo + 2)
        continue;
      power.fill(0);
      spectrumWindowPower([&](int j) { return std::complex<double>(input[j]); },
                          scratch, power, spectrumPlan(), false);
      // Outer guard where available; robust median inside the same box at a
      // source edge.
      int k = 0, guard = std::max(4, (hi - lo) / 4);
      for (int j = std::max(0, lo - guard); j < lo; ++j)
        noiseWork[k++] = power[j];
      for (int j = hi; j < std::min(FFT_SIZE, hi + guard); ++j)
        noiseWork[k++] = power[j];
      if (k < 4)
        for (int j = lo; j < hi; ++j)
          noiseWork[k++] = power[j];
      std::nth_element(noiseWork.begin(), noiseWork.begin() + k / 2,
                       noiseWork.begin() + k);
      double floor = std::max(1e-15, noiseWork[k / 2] / .69314718);
      double total = 0;
      for (int j = lo; j < hi; ++j)
        total += power[j];
      const double expected = floor * (hi - lo);
      energy[count] = float(total / spectrumPlan().coherentPower);
      noise[count++] = float(expected / spectrumPlan().coherentPower);
      if (total > expected * 2.3)
        for (int j = lo; j < hi; ++j)
          accumulated[j] += power[j] - floor;
    }
  }
  double obw() const {
    double total = 0;
    for (int i = lo; i < hi; ++i)
      total += std::max(0., accumulated[i]);
    if (total <= 1e-8)
      return 0;
    int l = lo, r = hi - 1;
    double sum = 0;
    while (l < r && (sum += std::max(0., accumulated[l])) < total * .005)
      ++l;
    sum = 0;
    while (r > l && (sum += std::max(0., accumulated[r])) < total * .005)
      --r;
    return l <= lo + 1 || r >= hi - 2 ? 0 : double(r - l + 1) * rate / FFT_SIZE;
  }
};
} // namespace sdr::signal_id
