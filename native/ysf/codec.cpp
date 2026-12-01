// SPDX-License-Identifier: GPL-3.0-or-later
#include "codec.h"
#include <cstring>
extern "C" void mbe_setRandomState(unsigned int *);
namespace ysf {
using namespace zare::speech;
void Codec::start(uint64_t token, uint64_t firstOrdinal) {
  cur_ = {};
  prev_ = {};
  enhanced_ = {};
  mbe_initMbeParms(&cur_, &prev_, &enhanced_);
  random_ = 1;
  active_ = true;
  token_ = token;
  next_ = firstOrdinal;
}
void Codec::end(uint64_t token) {
  if (token == token_)
    reset();
}
bool Codec::decode(const Unit &u, Result &r) {
  r = {};
  if (!active_ || u.token != token_ || u.ordinal != next_ ||
      (u.profile != Profile::YsfImbe4400 && u.profile != Profile::YsfAmbe2450))
    return false;
  ++next_;
  r.token = u.token;
  r.ordinal = u.ordinal;
  if (u.quality.erasure) {
    r.outcome = Outcome::Erasure;
    return true;
  }
  char bits[88]{}, status[64]{};
  const bool full = u.profile == Profile::YsfImbe4400;
  for (int n = 0; n < (full ? 88 : 49); ++n)
    bits[n] = bit(u.bits.data(), n);
  int e = 0, total = 0;
  mbe_setRandomState(&random_);
  if (full)
    mbe_processImbe4400Data(r.pcm.data(), &e, &total, status, bits, &cur_,
                            &prev_, &enhanced_, 3);
  else
    mbe_processAmbe2450Data(r.pcm.data(), &e, &total, status, bits, &cur_,
                            &prev_, &enhanced_, 3);
  mbe_setRandomState(nullptr);
  if (std::strchr(status, 'R') || std::strchr(status, 'M'))
    r.outcome = Outcome::Concealed;
  else if (std::strchr(status, 'T'))
    r.outcome = Outcome::Tone;
  return true;
}
} // namespace ysf
