// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once
#include <array>
#include <cstddef>
#include <cstdint>
namespace zare::framing {
// ETSI TS 102 361-1 BPTC(196,96), Hamming syndrome columns. Independent
// bounded implementation; checked against pinned MMDVMHost encoding.
namespace detail {
constexpr uint8_t rowChecks[] = {9, 11, 15, 7, 14, 5, 10, 13,
                                 3, 6,  12, 1, 2,  4, 8};
constexpr uint8_t colChecks[] = {15, 7, 14, 5, 10, 13, 3, 6, 12, 1, 2, 4, 8};
inline uint8_t syndrome(const uint8_t *b, int stride, const uint8_t *checks,
                        int n) {
  uint8_t s = 0;
  for (int i = 0; i < n; ++i)
    if (b[i * stride])
      s ^= checks[i];
  return s;
}
inline bool correct(uint8_t *b, int stride, const uint8_t *checks, int n) {
  const auto s = syndrome(b, stride, checks, n);
  if (!s)
    return false;
  for (int i = 0; i < n; ++i)
    if (checks[i] == s) {
      b[i * stride] ^= 1;
      return true;
    }
  return false;
}
} // namespace detail
inline bool dmrDataPayload(const uint8_t (&air)[196],
                           std::array<uint8_t, 12> &out) {
  using namespace detail;
  uint8_t b[196];
  for (int i = 0; i < 196; ++i)
    b[i] = air[(i * 181) % 196] & 1;
  for (int pass = 0; pass < 5; ++pass) {
    bool changed = false;
    for (int c = 0; c < 15; ++c)
      changed |= correct(b + 1 + c, 15, colChecks, 13);
    for (int r = 0; r < 9; ++r)
      changed |= correct(b + 1 + 15 * r, 1, rowChecks, 15);
    if (!changed)
      break;
  }
  for (int c = 0; c < 15; ++c)
    if (syndrome(b + 1 + c, 15, colChecks, 13))
      return false;
  for (int r = 0; r < 9; ++r)
    if (syndrome(b + 1 + 15 * r, 1, rowChecks, 15))
      return false;
  // Reserved bits must be zero. Do not enable restricted-access CRC bypass.
  if (b[1] || b[2] || b[3])
    return false;
  std::array<uint8_t, 12> result{};
  int bit = 0;
  for (int r = 0; r < 9; ++r)
    for (int c = r ? 0 : 3; c < 11; ++c) {
      result[bit / 8] |= b[1 + 15 * r + c] << (7 - bit % 8);
      ++bit;
    }
  out = result;
  return true;
}
inline uint16_t dmrDataCrc(const uint8_t *p, size_t n) {
  uint16_t crc = 0;
  for (size_t j = 0; j < n; ++j)
    for (int i = 7; i >= 0; --i) {
      bool top = ((crc >> 15) ^ (p[j] >> i)) & 1;
      crc <<= 1;
      if (top)
        crc ^= 0x1021;
    }
  return crc ^ 0xffff;
}
namespace detail {
inline uint8_t multiply(uint8_t a, uint8_t b) {
  unsigned result = 0, x = a;
  for (int i = 0; i < 8; ++i) {
    if (b & 1)
      result ^= x;
    b >>= 1;
    x <<= 1;
    if (x & 256)
      x ^= 0x11d;
  }
  return uint8_t(result);
}
} // namespace detail
inline bool dmrFullLc(const std::array<uint8_t, 12> &p, int type,
                      bool allowHeaderlessPrivate) {
  if (type != 1 && type != 2)
    return false;
  const int mask = type == 1 ? 0x96 : 0x99;
  // Roots alpha^1..3 over GF(256), primitive polynomial x^8+x^4+x^3+x^2+1.
  for (uint8_t root : {2, 4, 8}) {
    uint8_t syndrome = 0;
    for (size_t i = 0; i < p.size(); ++i)
      syndrome =
          detail::multiply(syndrome, root) ^ (p[i] ^ (i >= 9 ? mask : 0));
    if (syndrome)
      return false;
  }
  const int op = p[0] & 0x3f;
  const bool privateProtected =
      allowHeaderlessPrivate && op == 3 && (p[2] & 0x40);
  return !(p[0] & 0x80) && ((p[1] == 0 && (op == 0 || op == 3)) ||
                            (p[1] == 0x10 && (op == 0 || privateProtected)));
}
} // namespace zare::framing
