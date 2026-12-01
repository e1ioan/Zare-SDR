// SPDX-License-Identifier: GPL-3.0-or-later
// Only the APRS network writer is replaced; the gateway performs its own FICH,
// DCH and GPS decoding. No network connection is opened.
#include "GPS.h"
#include "YSFPayload.h"
#include <cstdio>
#include <cstring>
void Log(unsigned int, const char *, ...) {}
CAPRSWriter::CAPRSWriter(const std::string &, const std::string &,
                         const std::string &, bool)
    : m_idTimer(1000) {}
CAPRSWriter::~CAPRSWriter() = default;
void CAPRSWriter::write(const unsigned char *source, const char *,
                        unsigned char, float lat, float lon) {
  std::printf("%.10s %.6f %.6f\n", source, lat, lon);
}
static void printHex(const unsigned char *b, int count) {
  if (!count)
    std::putchar('-');
  for (int i = 0; i < count; ++i)
    std::printf("%02x", b[i]);
}
int main(int argc, char **argv) {
  CAPRSWriter sink("TEST", "", "", false);
  CGPS gps(&sink);
  CYSFFICH fich;
  bool blocks = argc == 2 && !std::strcmp(argv[1], "blocks");
  unsigned char frame[120]{};
  while (std::fread(frame, 1, 120, stdin) == 120) {
    if (!fich.decode(frame)) {
      if (blocks)
        std::puts("-");
      continue;
    }
    if (blocks) {
      CYSFPayload reader;
      unsigned char raw[6]{}, a[20]{}, b[20]{};
      fich.getRaw(raw);
      int na = 0, nb = 0;
      if (fich.getFI() != 1 || fich.getDT() == 1) {
        na = reader.readDataFRModeData1(frame, a) ? 20 : 0;
        nb = reader.readDataFRModeData2(frame, b) ? 20 : 0;
      } else if (fich.getDT() == 0)
        na = reader.readVDMode1Data(frame, a) ? 20 : 0;
      else if (fich.getDT() == 2)
        na = reader.readVDMode2Data(frame, a) ? 10 : 0;
      printHex(raw, 4);
      std::putchar(' ');
      printHex(a, na);
      std::putchar(' ');
      printHex(b, nb);
      std::putchar('\n');
    } else {
      if (fich.getFI() == 0 || (fich.getDT() == 2 && fich.getFN() == 0))
        gps.reset();
      gps.data(reinterpret_cast<const unsigned char *>("TEST1     "), frame,
               fich);
    }
  }
}
