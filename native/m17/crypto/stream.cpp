// SPDX-License-Identifier: LGPL-2.1-or-later
#include "stream.h"
#include <array>
#include <cstring>

extern "C" {
void m17_block128(const uint8_t *, uint8_t *);
void m17_block192(const uint8_t *, uint8_t *);
void m17_block256(const uint8_t *, uint8_t *);
}

namespace {
struct Polynomial {
  unsigned width;
  uint32_t taps;
};
constexpr Polynomial poly[] = {{8, 0xb8}, {16, 0xd008}, {24, 0xe10000}};
constexpr uint32_t step(uint32_t s, Polynomial p) {
  return ((s << 1) & ((1u << p.width) - 1)) | __builtin_parity(s & p.taps);
}
using Matrix = std::array<uint32_t, 24>;
constexpr uint32_t transformState(const Matrix &m, uint32_t s) {
  uint32_t next = 0;
  for (unsigned i = 0; s; ++i, s >>= 1)
    if (s & 1)
      next ^= m[i];
  return next;
}
// Public GF(2) transforms for 1, 2, 4 ... 16384 whole 128-bit frames.
struct Jumps {
  Matrix matrix[3][15]{};
  constexpr Jumps() {
    for (unsigned k = 0; k < 3; ++k) {
      for (unsigned i = 0; i < poly[k].width; ++i) {
        uint32_t s = 1u << i;
        for (unsigned b = 0; b < 128; ++b)
          s = step(s, poly[k]);
        matrix[k][0][i] = s;
      }
      for (unsigned j = 1; j < 15; ++j)
        for (unsigned i = 0; i < poly[k].width; ++i)
          matrix[k][j][i] =
              transformState(matrix[k][j - 1], matrix[k][j - 1][i]);
    }
  }
};
void wipe(void *v, size_t n) {
  auto *p = static_cast<volatile uint8_t *>(v);
  while (n--)
    *p++ = 0;
}
} // namespace
int m17_open_payload(int profile, const uint8_t *key, size_t length,
                     const uint8_t meta[14], uint16_t wire_fn,
                     uint8_t payload[16]) {
  constexpr unsigned sizes[] = {1, 2, 3, 16, 24, 32};
  if (!key || !meta || !payload || profile < 1 || profile > 6 ||
      length != sizes[profile - 1])
    return 0;
  const unsigned fn = wire_fn & 0x7fff;
  if (profile <= 3) {
    static constexpr Jumps jumps;
    uint32_t state = 0;
    for (size_t i = 0; i < length; ++i)
      state = (state << 8) | key[i];
    if (!state)
      return 0;
    unsigned k = unsigned(profile - 1);
    for (unsigned i = 0; i < 15; ++i)
      if ((fn >> i) & 1)
        state = transformState(jumps.matrix[k][i], state);
    for (unsigned byte = 0; byte < 16; ++byte)
      for (int bit = 7; bit >= 0; --bit) {
        state = step(state, poly[k]);
        payload[byte] ^= (state & 1) << bit;
      }
    wipe(&state, sizeof(state));
  } else {
    uint8_t counter[16];
    std::memcpy(counter, meta, 14);
    counter[14] = uint8_t(fn >> 8);
    counter[15] = uint8_t(fn);
    using Block = void (*)(const uint8_t *, uint8_t *);
    constexpr Block blocks[] = {m17_block128, m17_block192, m17_block256};
    blocks[profile - 4](key, counter);
    for (unsigned i = 0; i < 16; ++i)
      payload[i] ^= counter[i];
    wipe(counter, sizeof counter);
  }
  return 1;
}
