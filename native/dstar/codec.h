// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once
#include "../common/speech_unit.h"
extern "C" {
#include "../vendor/mbelib/mbelib.h"
}
namespace dstar {
class Codec {
  mbe_parms current_{}, previous_{}, enhanced_{};
  unsigned random_ = 1;

public:
  Codec() { mbe_initMbeParms(&current_, &previous_, &enhanced_); }
  zare::speech::Result decode(const zare::speech::Unit &unit);
};
} // namespace dstar
