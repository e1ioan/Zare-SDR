// SPDX-License-Identifier: GPL-3.0-only
// Air interleave is derived from DSDcc dstar.cpp dW/dX (F4EXB, 2016).
#pragma once
#include "../common/ambe_half_rate.h"
namespace dstar {
inline zare::speech::HalfRate recover(const uint8_t *air) {
  using namespace zare::speech;
  // C0 (including parity), C1, C2, C3 in most-significant coefficient order.
  static constexpr uint8_t airBit[72] = {
      7,  1,  11, 21, 31, 25, 35, 45, 55, 49, 59, 69, 6,  0,  10, 20, 30, 24,
      34, 44, 54, 48, 58, 68, 5,  15, 9,  19, 29, 39, 33, 43, 53, 63, 57, 67,
      4,  14, 8,  18, 28, 38, 32, 42, 52, 62, 56, 66, 3,  13, 23, 17, 27, 37,
      47, 41, 51, 61, 71, 65, 2,  12, 22, 16, 26, 36, 46, 40, 50, 60, 70, 64,
  };
  std::array<uint8_t, 9> channelWords{};
  for (unsigned n = 0; n < 72; ++n) {
    unsigned i = airBit[n];
    packBit(channelWords.data(), 4 * (n % 18) + n / 18,
            (air[i / 8] >> (i % 8)) & 1);
  }
  return recoverAmbeHalfRate(channelWords);
}
} // namespace dstar
