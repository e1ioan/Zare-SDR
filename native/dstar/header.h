// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once
#include <algorithm>
#include <array>
#include <cmath>
#include <cstdint>

namespace dstar {
using Header = std::array<uint8_t, 41>;
using Metrics = std::array<float, 660>;

inline uint16_t pfcs(const uint8_t *bytes, size_t count) {
  uint16_t crc = 0xffff;
  for (size_t i = 0; i < count; ++i) {
    crc ^= bytes[i];
    for (int j = 0; j < 8; ++j)
      crc = (crc >> 1) ^ ((crc & 1) ? 0x8408 : 0);
  }
  return ~crc;
}

inline bool validHeader(const Header &h) {
  if ((h[0] & 0x80) || pfcs(h.data(), 39) != (h[39] | (h[40] << 8)))
    return false;
  return std::all_of(h.begin() + 3, h.begin() + 39,
                     [](uint8_t c) { return c >= 32 && c <= 126; }) &&
         std::any_of(h.begin() + 27, h.begin() + 35,
                     [](uint8_t c) { return c != ' '; });
}

// Positive metrics indicate 1. Read the ragged 24-column interleaver by
// columns. The PN sequence starts with 0000111, then follows x^7 + x^4 + 1.
inline bool decodeHeader(const Metrics &air, Header &h) {
  Metrics coded{};
  unsigned pn = 0x07;
  size_t n = 0;
  for (int col = 0; col < 24; ++col) {
    for (int row = col; row < 660; row += 24) {
      coded[row] = (pn & 64) ? -air[n] : air[n];
      pn = ((pn << 1) | (((pn >> 6) ^ (pn >> 3)) & 1)) & 127;
      ++n;
    }
  }
  std::array<float, 4> cost{0, -1e20f, -1e20f, -1e20f};
  std::array<uint8_t, 330> trace{};
  for (int t = 0; t < 330; ++t) {
    std::array<float, 4> next{};
    for (int s = 0; s < 4; ++s) {
      int b = s & 1, d1 = s >> 1;
      float metric = (b ^ d1 ? 1.f : -1.f) * coded[2 * t] +
                     (b ? 1.f : -1.f) * coded[2 * t + 1];
      float a = cost[d1] + metric, z = cost[d1 + 2] - metric;
      if (z > a)
        trace[t] |= uint8_t(1 << s);
      next[s] = std::max(a, z);
    }
    cost = next;
  }
  int s = 0; // two zero tail bits, known terminal state
  h.fill(0);
  for (int t = 329; t >= 0; --t) {
    if (t < 328)
      h[t / 8] |= (s & 1) << (t % 8);
    s = (s >> 1) | (((trace[t] >> s) & 1) << 1);
  }
  return s == 0 && validHeader(h);
}
} // namespace dstar
