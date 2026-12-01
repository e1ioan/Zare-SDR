// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once
#include "../common/speech_unit.h"
extern "C" {
#include "../vendor/mbelib/mbelib.h"
}

namespace ysf {
// One instance per serialized stream. start resets predictors and RNG.
class Codec {
  mbe_parms cur_{}, prev_{}, enhanced_{};
  unsigned random_ = 1;
  bool active_ = false;
  uint64_t token_ = 0, next_ = 0;

public:
  void start(uint64_t token, uint64_t firstOrdinal = 0);
  void end(uint64_t token);
  void reset() { active_ = false; }
  bool decode(const zare::speech::Unit &, zare::speech::Result &);
};
} // namespace ysf
