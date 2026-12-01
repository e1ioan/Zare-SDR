// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once
#include "input_rates.h"
#include <complex>
namespace sdr {
// Common 48 kHz FM discriminator for 4800-baud digital voice. Protocols own
// pulse shaping, symbol timing and frame state. Output coordinate is the
// discriminator grid.
class FourFskChannel {
  static constexpr double pi = 3.141592653589793;
  const uint32_t rate_, stride_;
  rate_conversion::BoxcarCascade<std::complex<double>, 2, 32> coarse_;
  rate_conversion::Converter<std::complex<float>> filter_;
  const std::complex<double> step_;
  std::complex<double> lo_{1, 0};
  std::complex<float> previous_{};
  unsigned ncoCount_ = 0;
  static uint32_t strideFor(uint32_t rate) {
    if (rate < 48000 || rate > rate_conversion::maxClock)
      throw std::invalid_argument("4FSK IQ rate");
    return input_rates::fskStride(rate);
  }

public:
  FourFskChannel(uint32_t rate, int offset, int halfWidth, double cutoff)
      : rate_(rate), stride_(strideFor(rate)),
        filter_(rate_conversion::blackman(rate / stride_, 48000, 255, cutoff)),
        step_(std::polar(1., -2 * pi * offset / rate)) {
    if (std::abs(int64_t(offset)) + halfWidth > rate / 2)
      throw std::invalid_argument("4FSK channel outside IQ");
  }
  void reset() {
    coarse_.reset(stride_);
    filter_.reset();
    lo_ = {1, 0};
    previous_ = {};
    ncoCount_ = 0;
  }
  bool push(std::complex<float> iq, float &hz) {
    auto mixed = std::complex<double>(iq) * lo_;
    lo_ *= step_;
    bool rebase = ++ncoCount_ == 4096;
    if (rebase) {
      ncoCount_ = 0;
      lo_ /= std::abs(lo_);
    }
    std::complex<double> coarse;
    std::complex<float> channel;
    if (!coarse_.push(mixed, coarse, rebase) ||
        !filter_.push(std::complex<float>(coarse), channel))
      return false;
    const auto d = channel * std::conj(previous_);
    previous_ = channel;
    hz = std::atan2(d.imag(), d.real()) * float(48000 / (2 * pi));
    return true;
  }
  template <class Frame>
  void position(uint64_t origin, uint64_t tick, int pulseTaps,
                Frame &out) const {
    // CIC delay cancels its output grid shift. Include the 255-tap channel FIR,
    // half a discriminator sample and the linear-phase receive pulse response.
    uint64_t k = tick + 1;
    int64_t remainder = int64_t((k % 48000) * rate_ * 2) -
                        int64_t(pulseTaps) * rate_ - 128LL * stride_ * 96000;
    int64_t whole = int64_t(k / 48000 * rate_) + remainder / 96000;
    int64_t frac = remainder % 96000;
    if (frac < 0) {
      --whole;
      frac += 96000;
    }
    out.sample = origin + std::max<int64_t>(0, whole);
    out.fraction = whole < 0 ? 0 : frac;
  }
};
} // namespace sdr
