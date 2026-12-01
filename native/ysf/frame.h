// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once
#include <algorithm>
#include <array>
#include <cstdint>

namespace ysf {
constexpr uint64_t syncWord = 0xd471c9634dULL;
constexpr int symbols = 480, syncSymbols = 20, informationSymbols = 100;
using Bytes = std::array<uint8_t, 120>;
struct Fields {
  std::array<uint8_t, 4> bytes{};
  int fi() const { return bytes[0] >> 6; }
  int cm() const { return (bytes[0] >> 2) & 3; }
  int dt() const { return bytes[2] & 3; }
  int fn() const { return (bytes[1] >> 3) & 7; }
  int ft() const { return bytes[1] & 7; }
  bool subheader() const {
    return fi() == 1 && dt() == 3 && ft() == 1 && fn() == 0;
  }
  bool supported() const {
    return fi() != 3 && cm() != 2 && !(bytes[2] & 0x80) &&
           ((bytes[2] >> 3) & 7) < 3 &&
           (fi() != 1 || (fn() <= ft() && (bytes[0] & 3) <= (bytes[1] >> 6)));
  }
};
inline uint8_t dibit(const uint8_t *p, int i) {
  return (p[i / 4] >> (6 - 2 * (i % 4))) & 3;
}
inline int level(int d) {
  constexpr int levels[]{1, 3, -1, -3};
  return levels[d & 3];
}
inline uint8_t slice(double v) {
  return v > 2 ? 1 : v >= 0 ? 0 : v > -2 ? 2 : 3;
}
inline uint8_t pnBit(unsigned &state) {
  unsigned b = state & 1;
  state = (state >> 1) | (((state ^ (state >> 4)) & 1) << 8);
  return b;
}
inline bool crc(const uint8_t *data, int size) {
  uint16_t value = 0;
  for (int i = 0; i < size; i++) {
    value ^= uint16_t(data[i]) << 8;
    for (int j = 0; j < 8; j++)
      value = (value & 0x8000) ? (value << 1) ^ 0x1021 : value << 1;
  }
  return uint16_t(~value) == ((uint16_t(data[size]) << 8) | data[size + 1]);
}
// Soft sync fitting precedes hard symbol decisions. Each trellis starts and
// ends in state 0. Rows are twenty transmitted dibits, with five (FICH/DCH10)
// or nine (DCH20) rows.
template <int N, class Read>
inline std::array<uint8_t, (N + 7) / 8> viterbi(Read read,
                                                int *distance = nullptr) {
  std::array<uint16_t, N> paths{};
  std::array<int, 16> cost{}, next{};
  cost.fill(10000);
  cost[0] = 0;
  for (int t = 0; t < N; t++) {
    unsigned d = read((t % (N / 20)) * 20 + t / (N / 20));
    for (int s = 0; s < 16; s++) {
      unsigned pred = s >> 1, b = s & 1;
      unsigned expected = ((b ^ __builtin_parity(pred & 12)) << 1) |
                          (b ^ __builtin_parity(pred & 11));
      int a = cost[pred] + __builtin_popcount(expected ^ d);
      int z = cost[pred + 8] + __builtin_popcount((expected ^ 3) ^ d);
      if (z < a)
        paths[t] |= uint16_t(1u << s);
      next[s] = std::min(a, z);
    }
    cost = next;
  }
  std::array<uint8_t, (N + 7) / 8> bytes{};
  if (distance)
    *distance = cost[0];
  int s = 0;
  for (int t = N - 1; t >= 0; t--) {
    bytes[t / 8] |= (s & 1) << (7 - t % 8);
    s = (s >> 1) | (((paths[t] >> s) & 1) << 3);
  }
  return bytes;
}
inline unsigned syndrome(unsigned word) {
  for (int i = 22; i >= 11; i--)
    if (word & (1u << i))
      word ^= 0xc75u << (i - 11);
  return word;
}
inline bool golay(unsigned extended, unsigned &data, bool &clean) {
  // Perfect (23,12) code: each syndrome identifies a unique error of weight
  // <=3.
  static const auto corrections = [] {
    std::array<unsigned, 2048> table{};
    for (int a = 0; a < 23; a++) {
      const unsigned x = 1u << a;
      table[syndrome(x)] = x;
      for (int b = 0; b < a; b++) {
        const unsigned y = x | (1u << b);
        table[syndrome(y)] = y;
        for (int c = 0; c < b; c++) {
          const unsigned z = y | (1u << c);
          table[syndrome(z)] = z;
        }
      }
    }
    return table;
  }();
  unsigned w = extended >> 1, error = corrections[syndrome(w)];
  w ^= error;
  data = w >> 11;
  clean = clean && !error && ((extended & 1) == unsigned(__builtin_parity(w)));
  return __builtin_popcount(error) +
             int((extended & 1) ^ __builtin_parity(w)) <=
         3;
}
template <class Read>
inline bool fich(Read read, Fields &f, bool *pristine = nullptr) {
  int distance;
  auto bits = viterbi<100>(read, &distance);
  bool clean = distance == 0;
  uint64_t field = 0;
  for (int i = 0; i < 12; i += 3) {
    unsigned d;
    if (!golay((unsigned(bits[i]) << 16) | (unsigned(bits[i + 1]) << 8) |
                   bits[i + 2],
               d, clean))
      return false;
    field = (field << 12) | d;
  }
  uint8_t bytes[6]{};
  for (int i = 5; i >= 0; i--) {
    bytes[i] = uint8_t(field);
    field >>= 8;
  }
  if (!crc(bytes, 4))
    return false;
  if (pristine)
    *pristine = clean;
  std::copy_n(bytes, 4, f.bytes.begin());
  return true;
}
struct Channel {
  uint8_t size = 0;
  std::array<uint8_t, 20> bytes{};
};
template <int N, class Read> inline bool dataChannel(Read read, Channel &out) {
  auto bytes = viterbi<N>(read);
  constexpr int length = (N - 4) / 8 - 2;
  if (!crc(bytes.data(), length))
    return false;
  out.size = length;
  unsigned pn = 0x1c9;
  for (int i = 0; i < length; i++) {
    unsigned mask = 0;
    for (int j = 0; j < 8; j++)
      mask = (mask << 1) | pnBit(pn);
    out.bytes[i] = bytes[i] ^ mask;
  }
  return true;
}
struct Payload {
  std::array<Channel, 2> data{};
  int rejects = 0;
  bool proof() const { return data[0].size || data[1].size; }
};
inline Payload decodeChannels(const Fields &f, const uint8_t *p) {
  Payload out;
  if (!f.supported())
    return out;
  if (f.fi() != 1 || f.dt() == 1 || f.dt() == 0) {
    int channels = f.fi() == 1 && f.dt() == 0 ? 1 : 2;
    for (int c = 0; c < channels; c++)
      if (!dataChannel<180>(
              [&](int n) { return dibit(p, 72 * (n / 36) + 36 * c + n % 36); },
              out.data[c]))
        ++out.rejects;
  } else if (f.dt() == 2) {
    if (!dataChannel<100>(
            [&](int n) { return dibit(p, 72 * (n / 20) + n % 20); },
            out.data[0]))
      ++out.rejects;
  } else if (f.subheader()) {
    if (!dataChannel<180>([&](int n) { return dibit(p, n); }, out.data[0]))
      ++out.rejects;
  }
  return out;
}
} // namespace ysf
