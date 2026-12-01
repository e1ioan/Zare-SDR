// SPDX-License-Identifier: GPL-3.0-or-later
#include "speech.h"
#include "../common/ambe_half_rate.h"

namespace ysf {
namespace {
using namespace zare::speech;
void vd1(Unit &u, const uint8_t *air) {
  std::array<uint8_t, 9> bytes;
  std::copy_n(air, bytes.size(), bytes.begin());
  auto recovered = recoverAmbeHalfRate(bytes);
  std::copy(recovered.bits.begin(), recovered.bits.end(), u.bits.begin());
  u.quality = recovered.quality;
  u.quality.erasure = u.quality.total > 3;
}
void vd2(Unit &u, const uint8_t *air) {
  unsigned pn = 0x1c9;
  std::array<int, 104> raw{};
  for (int j = 0; j < 104; ++j)
    raw[j] = bit(air, 4 * (j % 26) + j / 26) ^ pnBit(pn);
  for (int i = 0; i < 27; ++i) {
    int sum = raw[3 * i] + raw[3 * i + 1] + raw[3 * i + 2];
    packBit(u.bits.data(), i, sum >= 2);
    u.quality.total += sum != 0 && sum != 3;
  }
  for (int i = 0; i < 22; ++i)
    packBit(u.bits.data(), 27 + i, raw[81 + i]);
  u.quality.erasure = raw[103] || u.quality.total > 7;
}

// Hamming(15,11): systematic bits occupy the non-power-of-two
// parity-check columns in ascending order, following the four parity bits.
unsigned hammingData(unsigned word, uint8_t &errors) {
  unsigned syndrome = word & 15;
  unsigned pos = 4;
  for (unsigned col = 3; col <= 15; ++col) {
    if ((col & (col - 1)) == 0)
      continue;
    if ((word >> pos++) & 1)
      syndrome ^= col;
  }
  if (syndrome) {
    ++errors;
    // Apply the one-based syndrome directly to the received word, including
    // damaged parity positions.
    word ^= 1u << (syndrome - 1);
  }
  return word >> 4;
}
void fullRate(Unit &u, const uint8_t *air) {
  // Invert the six-column air interleave directly in systematic word order.
  unsigned stream = 0, parameter = 0, pn = 0;
  for (unsigned row = 0; row < 8; ++row) {
    const unsigned width = row < 4 ? 23 : row < 7 ? 15 : 7;
    const unsigned dataWidth = row < 4 ? 12 : row < 7 ? 11 : 7;
    unsigned word = 0;
    for (unsigned n = 0; n < width; ++n, ++stream) {
      unsigned phase = stream % 24;
      unsigned value = bit(air, 6 * phase + ((stream / 24) ^ (phase & 1)));
      if (row > 0 && row < 7) {
        pn = (173 * pn + 13849) & 0xffff;
        value ^= pn >> 15;
      }
      word = (word << 1) | value;
    }
    unsigned data = word;
    if (row < 4) {
      bool clean = true;
      // FICH's perfect Golay(23,12) decoder returns systematic data
      // independently of its extended parity/admission verdict.
      golay(word << 1, data, clean);
      u.quality.total += __builtin_popcount((word >> 11) ^ data);
      if (row == 0) {
        u.quality.first = u.quality.total;
        pn = data << 4;
      }
    } else if (row < 7) {
      data = hammingData(word, u.quality.total);
    }
    for (unsigned n = dataWidth; n > 0; --n)
      packBit(u.bits.data(), parameter++, data >> (n - 1));
  }
  u.quality.erasure = u.quality.total > 5;
}
} // namespace

unsigned recoverSpeech(const Fields &f, const std::array<uint8_t, 90> &payload,
                       uint64_t token, uint64_t ordinal,
                       std::array<Unit, 5> &out) {
  if (!f.supported() || f.fi() != 1 || f.dt() == 1)
    return 0;
  const int first = f.subheader() ? 3 : 0;
  for (int i = first; i < 5; ++i) {
    Unit &u = out[i - first];
    u = {};
    u.profile = f.dt() == 3 ? Profile::YsfImbe4400 : Profile::YsfAmbe2450;
    u.token = token;
    u.ordinal = ordinal++;
    const uint8_t *air = payload.data() + 18 * i;
    if (f.dt() == 0)
      vd1(u, air + 9);
    else if (f.dt() == 2)
      vd2(u, air + 5);
    else
      fullRate(u, air);
    if (u.quality.erasure)
      u.bits.fill(0);
  }
  return 5 - first;
}
} // namespace ysf
