// SPDX-License-Identifier: GPL-3.0-or-later
// Linked only to the external DSDcc and mbelib checkouts.
#include "dsd_decoder.h"
extern "C" {
#include "mbelib.h"
}
#include <cstdio>
#include <cstdlib>
#include <cstring>
int feedDibit = -1;
static int mode = 0, family = 0;
static mbe_parms cur, prev, enh;
static unsigned excitation = 1;
extern "C" float referenceRandom() {
  unsigned x = excitation;
  x ^= x << 13;
  x ^= x >> 17;
  x ^= x << 5;
  excitation = x;
  return float(x >> 8) / 16777216.f;
}
static void resetSpeech() {
  mbe_initMbeParms(&cur, &prev, &enh);
  excitation = 1;
  family = 0;
}
void traceBits(char *imbe, char *ambe) {
  int count = imbe ? 88 : 49;
  if (family != count)
    resetSpeech();
  family = count;
  char *v = imbe ? imbe : ambe;
  std::printf("%d ", mode);
  for (int i = 0; i < count; i++)
    std::putchar('0' + v[i]);
  short pcm[160];
  int e = 0, t = 0;
  char status[64]{};
  if (imbe)
    mbe_processImbe4400Data(pcm, &e, &t, status, imbe, &cur, &prev, &enh, 3);
  else
    mbe_processAmbe2450Data(pcm, &e, &t, status, ambe, &cur, &prev, &enh, 3);
  std::printf(" ");
  for (size_t i = 0; i < sizeof(pcm); i++)
    std::printf("%02x", reinterpret_cast<unsigned char *>(pcm)[i]);
  std::puts("");
}
void traceMatrix(char matrix[4][24]) {
  char bits[49];
  mbe_eccAmbe3600x2450C0(matrix);
  mbe_demodulateAmbe3600x2450Data(matrix);
  mbe_eccAmbe3600x2450Data(matrix, bits);
  traceBits(nullptr, bits);
}
static unsigned char packed[120];
static FILE *capture = nullptr;
void referenceDibit(int index, int dibit) {
  if (index == 0) {
    memset(packed, 0, sizeof(packed));
    memcpy(packed, "\xd4\x71\xc9\x63\x4d", 5);
  }
  if (index >= 460)
    return;
  packed[5 + index / 4] |= dibit << (6 - 2 * (index % 4));
  if (index == 459 && capture)
    fwrite(packed, 1, 120, capture);
}
int main(int argc, char **argv) {
  DSDcc::DSDDecoder decoder;
  resetSpeech();
  if (argc == 3 && !strcmp(argv[1], "capture")) {
    capture = fopen(argv[2], "wb");
    if (!capture)
      return 2;
    decoder.setQuiet();
    decoder.setDecodeMode(DSDcc::DSDDecoder::DSDDecodeAuto, false);
    decoder.setDecodeMode(DSDcc::DSDDecoder::DSDDecodeYSF, true);
    short x;
    while (fread(&x, 2, 1, stdin) == 1)
      decoder.run(x);
    fclose(capture);
    return 0;
  }
  auto &ysf = const_cast<DSDcc::DSDYSF &>(decoder.getYSFDecoder());
  unsigned char air[120];
  while (fread(air, 1, 120, stdin) == 120) {
    ysf.init();
    for (int j = 20; j < 480; j++) {
      feedDibit = (air[j / 4] >> (6 - 2 * (j % 4))) & 3;
      ysf.process();
      if (j == 119) {
        if (ysf.getFICHError() != DSDcc::DSDYSF::FICHNoError)
          return 4;
        mode = ysf.getFICH().getDataType();
        if (ysf.getFICH().getFrameInformation() !=
            DSDcc::DSDYSF::FICommunication)
          resetSpeech();
      }
    }
  }
}
