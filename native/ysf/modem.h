// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once
#include "../common/four_fsk_channel.h"
#include "frame.h"
namespace ysf {
enum Kind { Accepted = 1, BadFich, Lost, Reserved };
struct Frame {
  Kind kind = BadFich;
  uint64_t sample = 0;
  int fraction = 0;
  Fields fields{};
  Payload channels{};
  std::array<uint8_t, 90> payload{};
};
class Modem {
public:
  Modem(uint32_t rate, int offset);
  void reset(uint64_t first);
  bool push(std::complex<float> iq, Frame &out);

private:
  struct Fit {
    double error = 1, bias = 0, scale = 0;
    uint64_t tick = 0;
  };
  sdr::FourFskChannel channel_;
  const double dcWeight_;
  std::complex<double> dc_{};
  std::array<float, 101> pulse_{}, disc_{};
  std::array<float, 256> history_{};
  int collected_ = -1;
  Bytes wire_{};
  Fit best_{};
  uint64_t origin_ = 0, tick_ = 0, decide_ = 0, next_ = 0, lossAt_ = 0;
  Fit match(uint64_t tick) const;
};
} // namespace ysf
