// SPDX-License-Identifier: GPL-3.0-or-later
#include "codec.h"
#include <cstring>
extern "C" void mbe_setRandomState(unsigned int *);
namespace dstar {
zare::speech::Result Codec::decode(const zare::speech::Unit &unit) {
  using namespace zare::speech;
  Result result;
  result.token = unit.token;
  result.ordinal = unit.ordinal;
  if (unit.quality.erasure) {
    result.outcome = Outcome::Erasure;
    mbe_initMbeParms(&current_, &previous_, &enhanced_);
    return result;
  }
  char parameters[49], status[64]{};
  for (unsigned i = 0; i < 49; ++i)
    parameters[i] = bit(unit.bits.data(), i);
  int first = unit.quality.first, total = unit.quality.total;
  mbe_setRandomState(&random_);
  mbe_processAmbe2400Data(result.pcm.data(), &first, &total, status, parameters,
                          &current_, &previous_, &enhanced_, 3);
  mbe_setRandomState(nullptr);
  if (std::strchr(status, 'E') || std::strchr(status, 'M'))
    result.outcome = Outcome::Erasure;
  else if (std::strchr(status, 'R'))
    result.outcome = Outcome::Concealed;
  else if (std::strchr(status, 'T'))
    result.outcome = Outcome::Tone;
  return result;
}
} // namespace dstar
