// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once
#include <array>
#include <cstdint>
namespace m17 {
enum Kind : uint8_t { Link = 1, Stream, Packet, End, Lost, Unsupported };
// Wire bytes: LSF[30], stream FN+data[18] then LICH[6], or packet[26].
// Invalid LICH is represented by an impossible index (0xff in byte 23).
struct Frame {
  Kind kind{};
  bool reliable = false;
  uint64_t sample = 0;
  uint32_t fraction = 0; // denominator 96000, original complex samples
  std::array<uint8_t, 30> bytes{};
};
void decode(Kind kind, const float *symbols, Frame &out);
} // namespace m17
