// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once
#include "../common/four_fsk_channel.h"
#include "frame.h"
#include <complex>

namespace m17 {
class Modem {
public:
  Modem(uint32_t rate, int offset);
  void reset(uint64_t origin);
  // One bounded streaming result per input sample at most.
  bool push(std::complex<float> iq, Frame &out);

private:
  sdr::FourFskChannel channel_;
  uint64_t origin_ = 0, tick_ = 0, nextSymbol_ = 0, syncTick_ = 0,
           deadline_ = 0;
  int count_ = 0;
  bool receiving_ = false, tracking_ = false;
  Kind kind_ = Lost;
  struct Fit {
    Kind kind = Lost;
    float error = 1, bias = 0, scale = 1;
    uint64_t tick = 0;
  };
  Fit best_;
  uint64_t decide_ = 0;
  std::array<float, 81> taps_{}, disc_{};
  std::array<float, 256> samples_{};
  std::array<float, 184> payload_{};
  Fit sync() const;
  void position(uint64_t tick, Frame &out) const;
};
} // namespace m17
