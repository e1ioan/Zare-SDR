// SPDX-License-Identifier: GPL-3.0-or-later
// Test executable only. stdin records: four FICH octets, two 20-byte DCHs,
// 90 arbitrary voice bytes. stdout: encoded 120-byte over-the-air frames.
#include <array>
#include <cstdio>
#include <cstring>
#include <string>
// This MMDVMHost pin exposes no setters for DT/CM. Set the four information
// octets in the test harness; the upstream encoder supplies CRC, Golay, K=5 and
// interleave.
#define private public
#include "YSFFICH.h"
#undef private
#include "CRC.h"
#include "YSFConvolution.h"
#include "YSFDefines.h"
#include "YSFPayload.h"

static const unsigned char pn[] = {0x93, 0xD7, 0x51, 0x21, 0x9C, 0x2F, 0x6C,
                                   0xD0, 0xEF, 0x0F, 0xF8, 0x3D, 0xF1};
static int get(const unsigned char *b, int i) {
  return (b[i / 8] >> (7 - i % 8)) & 1;
}
static void put(unsigned char *b, int i, int v) {
  if (v)
    b[i / 8] |= 0x80 >> (i % 8);
}
int main() {
  unsigned char req[134];
  while (fread(req, 1, sizeof(req), stdin) == sizeof(req)) {
    unsigned char frame[120]{}, both[120]{};
    memcpy(frame, YSF_SYNC_BYTES, 5);
    CYSFFICH h;
    memcpy(h.m_fich, req, 4);
    h.encode(frame);
    CYSFPayload data;
    data.writeHeader(both, req + 4, req + 24);
    const int dt = h.getDT(), fi = h.getFI();
    if (fi != 1 || dt == 1)
      memcpy(frame + 30, both + 30, 90);
    else {
      const bool sub = dt == 3 && h.getFN() == 0 && h.getFT() == 1;
      if (sub)
        for (int j = 0; j < 5; j++)
          memcpy(frame + 30 + 9 * j, both + 30 + 18 * j, 9);
      unsigned char shortData[13]{}, coded[25]{};
      if (dt == 2) {
        for (int i = 0; i < 10; i++)
          shortData[i] = req[4 + i] ^ pn[i];
        CCRC::addCCITT162(shortData, 12);
        CYSFConvolution conv;
        conv.encode(shortData, coded, 100);
      }
      CAMBEFEC fec;
      for (int i = 0; i < 5; i++) {
        unsigned char *slot = frame + 30 + 18 * i, *seed = req + 44 + 18 * i;
        if (dt == 0) {
          memcpy(slot, both + 30 + 18 * i, 9);
          memcpy(slot + 9, seed, 9);
          fec.regenerateYSFDN(slot + 9);
        } else if (dt == 2) {
          for (int b = 0; b < 40; b++) {
            int n = 20 * i + b / 2;
            put(slot, b, get(coded, 2 * ((n % 20) * 5 + n / 20) + (b % 2)));
          }
          for (int air = 0; air < 104; air++) {
            int k = (air % 4) * 26 + air / 4;
            int bit = k < 81    ? get(seed, k / 3)
                      : k < 103 ? get(seed, k - 81 + 27)
                                : 0;
            put(slot + 5, air, bit ^ get(pn, k));
          }
        } else if (!sub || i >= 3) {
          memcpy(slot, seed, 18);
          fec.regenerateIMBE(slot);
        }
      }
    }
    if (fwrite(frame, 1, sizeof(frame), stdout) != sizeof(frame))
      return 1;
  }
  return ferror(stdin) ? 1 : 0;
}
