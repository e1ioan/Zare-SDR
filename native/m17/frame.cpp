// SPDX-License-Identifier: GPL-3.0-or-later
#include "frame.h"
#include <algorithm>
#include <cmath>
#include <limits>

namespace m17 {
namespace {
// Constants and air bit order from the M17 RF specification, 2.1.1.
constexpr uint8_t randomizer[] = {
    0xd6, 0xb5, 0xe2, 0x30, 0x82, 0xff, 0x84, 0x62, 0xba, 0x4e, 0x96, 0x90,
    0xd8, 0x98, 0xdd, 0x5d, 0x0c, 0xc8, 0x52, 0x43, 0x91, 0x1d, 0xf8, 0x6e,
    0x68, 0x2f, 0x35, 0xda, 0x14, 0xea, 0xcd, 0x76, 0x19, 0x8d, 0xd5, 0x80,
    0xd1, 0x33, 0x87, 0x13, 0x57, 0x18, 0x2d, 0x29, 0x78, 0xc3};
constexpr int parity(unsigned x) { return __builtin_parity(x); }
constexpr auto golayTable() {
  std::array<uint32_t, 4096> result{};
  constexpr int rows[] = {0x8eb, 0x93e, 0xa97, 0xdc6, 0x367, 0x6cd,
                          0xd99, 0x3da, 0x7b4, 0xf68, 0x63b, 0xc75};
  for (unsigned d = 0; d < result.size(); ++d) {
    unsigned p = 0;
    for (int j = 0; j < 12; ++j)
      if (d & (1u << j))
        p ^= rows[j];
    result[d] = (d << 12) | p;
  }
  return result;
}
constexpr auto golay = golayTable();
int correctGolay(const float *bits) {
  unsigned word = 0;
  for (int i = 0; i < 24; ++i)
    word = (word << 1) | (bits[i] > 0);
  if (golay[word >> 12] == word)
    return word >> 12;
  for (unsigned i = 0; i < golay.size(); ++i)
    if (__builtin_popcount(word ^ golay[i]) <= 3)
      return i;
  return -1;
}
bool present(Kind k, int i) {
  if (k == Link)
    return i % 61 % 4 != 2;
  return k == Stream ? i % 12 != 11 : i % 8 != 7;
}
// Trellis starts and terminates at zero. A puncture contributes zero
// likelihood.
bool viterbi(const float *bits, Kind kind, uint8_t *out) {
  const int n = kind == Link ? 240 : (kind == Stream ? 144 : 206);
  uint16_t predecessor[244]{};
  std::array<float, 16> cost;
  cost.fill(1e8f);
  cost[0] = 0;
  int used = 0;
  float strength = 0;
  for (int i = 0; i < n + 4; ++i) {
    float llr[2]{};
    for (int b = 0; b < 2; ++b)
      if (present(kind, 2 * i + b)) {
        llr[b] = bits[used++];
        strength += std::abs(llr[b]);
      }
    std::array<float, 16> next;
    for (int dest = 0; dest < 16; ++dest) {
      auto metric = [&](int prev) {
        int reg = (prev << 1) | (dest & 1);
        return cost[prev] +
               std::max(0.f, (parity(reg & 0x19) ? -1 : 1) * llr[0]) +
               std::max(0.f, (parity(reg & 0x17) ? -1 : 1) * llr[1]);
      };
      int prev = dest >> 1;
      float low = metric(prev), high = metric(prev | 8);
      next[dest] = std::min(low, high);
      if (high < low)
        predecessor[i] |= uint16_t(1u << dest);
    }
    cost = next;
  }
  int state = 0;
  for (int i = n + 3; i >= 0; --i) {
    if (i < n)
      out[i / 8] |= (state & 1) << (7 - i % 8);
    state = (state >> 1) | (((predecessor[i] >> state) & 1) << 3);
  }
  return strength > used * .32f && cost[0] < strength * .045f;
}
} // namespace
void decode(Kind kind, const float *symbols, Frame &out) {
  out.kind = kind;
  out.bytes.fill(0);
  float bits[368];
  for (int i = 0; i < 368; ++i) {
    float s = symbols[i / 2];
    // Gray sign bit, then outer-level bit. Clip impulsive samples.
    float llr = std::clamp(i % 2 ? std::abs(s) - 2.f : -s, -2.f, 2.f);
    if (randomizer[i / 8] & (0x80 >> (i % 8)))
      llr = -llr;
    bits[(45 * i + 92 * i * i) % 368] = llr;
  }
  out.reliable =
      viterbi(bits + (kind == Stream ? 96 : 0), kind, out.bytes.data());
  if (kind != Stream)
    return;
  for (int i = 0; i < 4; ++i) {
    int d = correctGolay(bits + 24 * i);
    if (d < 0) {
      out.bytes[23] = 0xff;
      return;
    }
    for (int j = 0; j < 12; ++j) {
      int b = i * 12 + j;
      out.bytes[18 + b / 8] |= ((d >> (11 - j)) & 1) << (7 - b % 8);
    }
  }
}
} // namespace m17
