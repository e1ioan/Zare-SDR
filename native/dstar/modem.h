// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once
#include "../common/four_fsk_channel.h"
#include "symbols.h"
namespace dstar {
class Modem {
  sdr::FourFskChannel channel_;
  Symbols symbols_;
  uint64_t origin_ = 0;

public:
  Modem(uint32_t rate, int offset) : channel_(rate, offset, 4500, 3900) {
    reset(0);
  }
  void reset(uint64_t origin) {
    origin_ = origin;
    channel_.reset();
    symbols_.reset();
  }
  bool push(std::complex<float> iq, Frame &out) {
    float hz;
    if (!channel_.push(iq, hz) || !symbols_.push(hz, out))
      return false;
    channel_.position(origin_, symbols_.position(), 3, out);
    return true;
  }
};
} // namespace dstar
