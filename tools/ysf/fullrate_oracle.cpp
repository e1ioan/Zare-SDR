// SPDX-License-Identifier: GPL-3.0-or-later
// OP25 independently recovers the eight systematic codewords. The supplied
// interleave table is extracted from pinned MMDVMHost by check_speech.py.
#include "air_order.h"
#include "op25_imbe_frame.h"
#include <cstdio>
extern "C" {
#include "mbelib.h"
}
static unsigned seed = 1;
extern "C" float referenceRandom() {
  unsigned x = seed;
  x ^= x << 13;
  x ^= x >> 17;
  x ^= x << 5;
  seed = x;
  return float(x >> 8) / 16777216.f;
}
int main() {
  mbe_parms a{}, b{}, c{};
  mbe_initMbeParms(&a, &b, &c);
  unsigned char air[18];
  while (fread(air, 1, 18, stdin) == 18) {
    voice_codeword word(144);
    for (int i = 0; i < 144; i++) {
      int j = order[i];
      word[i] = (air[j / 8] >> (7 - j % 8)) & 1;
    }
    uint32_t u[8], e0, et;
    imbe_header_decode(word, u[0], u[1], u[2], u[3], u[4], u[5], u[6], u[7], e0,
                       et);
    u[7] >>= 1;
    char bits[88], status[64]{};
    int n = 0;
    for (int i = 0; i < 8; i++)
      for (int j = (i < 4 ? 12 : i < 7 ? 11 : 7) - 1; j >= 0; j--) {
        bits[n++] = (u[i] >> j) & 1;
        putchar('0' + bits[n - 1]);
      }
    int err = 0, total = 0;
    short pcm[160];
    mbe_processImbe4400Data(pcm, &err, &total, status, bits, &a, &b, &c, 3);
    printf(" ");
    for (size_t j = 0; j < sizeof(pcm); j++)
      printf("%02x", reinterpret_cast<unsigned char *>(pcm)[j]);
    puts("");
  }
}
