// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once

#include "../../../../../native/common/input_rates.h"

namespace sdr::signal_id {
inline rate_conversion::Specification analysisBase(unsigned rate, unsigned stride) {
  return rate_conversion::blackman(rate / stride, input_rates::audioRate, 161,
                                   23500);
}

inline rate_conversion::Specification analysisNarrow(unsigned width) {
  return rate_conversion::blackman(input_rates::audioRate, input_rates::audioRate,
                                   width < 12000 ? 161 : 33,
                                   std::min(20000., width * .4933333));
}

struct NoiseCalibration {
  double scale = 1.; // wide FFT box already supplies in-box noise power
  double guardHz = 0.;
};

// Phase-zero, centered FIR response. Both analysis plans are symmetric at
// phase zero; the other fractional base phases differ by their delay and
// small windowing errors. The host noise sweep checks that approximation.
inline double centeredResponse(const rate_conversion::Plan<float> &plan,
                               double hz) {
  const auto &spec = plan.specification();
  const auto *t = plan.coefficients(0);
  const unsigned half = spec.length / 2;
  const double omega = 6.283185307179586 * hz / spec.inputRate;
  double sum = t[half];
  for (unsigned k = 1; k <= half; ++k)
    sum += (double(t[half - k]) + t[half + k]) * std::cos(omega * k);
  return sum;
}

// Estimate the ratio E|selected|² / E|aligned broad - selected|² for white
// normalized source noise. The residual is a subtraction of correlated
// channels, NOT an ideal rectangular guard-band filter. Integrate the real
// shared FIR coefficients, including the base response and the two-boxcar
// decimation's colored noise. Integrating over the coarse input Nyquist
// interval also accounts for base-resampler alias contributions: Hn(f) is
// periodic on the 64 kHz output clock. Runs once before the tap is attached.
inline NoiseCalibration calibrateNoise(const rate_conversion::Plan<float> &base,
                                       const rate_conversion::Plan<float> &narrow,
                                       unsigned stride) {
  const double coarseRate = base.specification().inputRate;
  const double d2 = double(stride) * stride;
  // The two normalized boxcars followed by decimation by D have an FIR
  // of length 2D-1. Only adjacent coarse outputs share source samples.
  // Normalize their noise spectrum at DC to one.
  const double variance = (2 * d2 + 1) / (3 * d2);
  const double covariance = (d2 - 1) / (6 * d2);
  const unsigned steps = std::max(1u, unsigned(std::ceil(coarseRate / 250.)));
  const double df = coarseRate / (2 * steps);
  double selected = 0., residual = 0.;
  for (unsigned k = 0; k < steps; ++k) {
    const double f = (k + .5) * df;
    const double b = centeredResponse(base, f);
    const double n = centeredResponse(narrow, f);
    const double weight = b * b *
        (variance + 2 * covariance * std::cos(6.283185307179586 * f / coarseRate));
    selected += weight * n * n;
    residual += weight * (1 - n) * (1 - n);
  }
  return {selected / std::max(residual, 1e-15), residual * df};
}
} // namespace sdr::signal_id
