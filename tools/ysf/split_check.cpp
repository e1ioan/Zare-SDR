// SPDX-License-Identifier: GPL-3.0-or-later
// The baseline includes are the pristine build 235 native directories.
#define ysf baseline
#include <speech.h>
#undef ysf
#include "../../native/ysf/codec.h"
#include "../../native/ysf/speech.h"
#include <cassert>
#include <cstdio>
#include <dmr.h>
using namespace zare::speech;

static int firstStage(int dt, const uint8_t *air) {
  if (dt == 0) {
    char matrix[4][24]{};
    DSDcc::DSDDMR::unpackVoice(air, matrix);
    return mbe_eccAmbe3600x2450C0(matrix);
  }
  if (dt == 2)
    return 0;
  char matrix[8][23]{};
  for (int i = 0; i < 144; ++i) {
    int j = 24 * ((i % 6) ^ ((i / 6) & 1)) + i / 6;
    if (j < 23)
      matrix[0][22 - j] = bit(air, i);
  }
  return mbe_eccImbe7200x4400C0(matrix);
}

int main() {
  ysf::Fields f;
  std::array<uint8_t, 90> payload;
  baseline::Speech original;
  ysf::Codec codec;
  uint64_t token = 0, ordinal = 0;
  int family = -1, count = 0, erased = 0, concealed = 0;
  while (fread(f.bytes.data(), 1, 4, stdin) == 4) {
    assert(fread(payload.data(), 1, 90, stdin) == 90);
    if (f.fi() != 1 || family != (f.dt() == 3 ? 88 : 49)) {
      codec.end(token);
      codec.start(++token);
      ordinal = 0;
      family = f.dt() == 3 ? 88 : 49;
      original = baseline::Speech();
    }
    std::array<Unit, 5> units;
    auto n = ysf::recoverSpeech(f, payload, token, ordinal, units);
    assert(n == (!f.supported() || f.fi() != 1 || f.dt() == 1 ? 0u
                 : f.subheader()                              ? 2u
                                                              : 5u));
    for (unsigned i = 0; i < n; ++i) {
      const auto &u = units[i];
      auto air = payload.data() + 18 * (i + (f.subheader() ? 3 : 0)) +
                 (f.dt() == 0   ? 9
                  : f.dt() == 2 ? 5
                                : 0);
      auto old = baseline::speechBits(f.dt(), air);
      assert(u.profile ==
             (family == 88 ? Profile::YsfImbe4400 : Profile::YsfAmbe2450));
      assert(u.quality.first == firstStage(f.dt(), air));
      assert(u.quality.total == old.corrections &&
             u.quality.erasure == !old.usable);
      for (int j = 0; j < 88; ++j)
        if (bit(u.bits.data(), j) !=
            unsigned(old.usable && j < old.size && old.bits[j])) {
          fprintf(stderr, "mismatch unit %d dt %d bit %d first %d total %d\n",
                  count, f.dt(), j, u.quality.first, u.quality.total);
          abort();
        }
      Result r;
      assert(u.token == token && u.ordinal == ordinal++);
      Unit stale = u;
      --stale.token;
      assert(!codec.decode(stale, r));
      assert(codec.decode(u, r) && r.token == token && r.ordinal == u.ordinal);
      std::array<short, 160> pcm;
      bool good = original.decode(old, pcm.data());
      assert(pcm == r.pcm);
      assert(good ==
             (r.outcome == Outcome::Speech || r.outcome == Outcome::Tone));
      assert((r.outcome == Outcome::Erasure) == !old.usable);
      erased += r.outcome == Outcome::Erasure;
      concealed += r.outcome == Outcome::Concealed;
      assert(!codec.decode(u, r));
      ++count;
    }
  }
  codec.end(token);
  Result r;
  Unit late;
  late.token = token;
  late.ordinal = ordinal;
  late.profile = Profile::YsfAmbe2450;
  assert(!codec.decode(late, r));
  printf(
      "%d units, %d admission erasures, %d concealed, %d exact PCM samples\n",
      count, erased, concealed, count * 160);
  return count ? 0 : 1;
}
