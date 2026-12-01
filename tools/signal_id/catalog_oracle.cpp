// SPDX-License-Identifier: GPL-3.0-or-later
// Fixture generator linked only to the pinned independent MMDVMHost/DSDcc
// encoders.
#include "DStarDefines.h"
#include "NXDNDefines.h"
#include "NXDNLICH.h"
#include "P25Defines.h"
#include "P25NID.h"
#include "YSFDefines.h"
#include "YSFFICH.h"
#include "fec.h"
#include <array>
#include <cstdio>
#include <cstring>
#include <string>
int main(int argc, char **argv) {
  if (argc != 2)
    return 2;
  const std::string kind(argv[1]);
  std::array<unsigned char, 216> frame{};
  unsigned n = 0;
  if (kind == "p25a" || kind == "p25b") {
    CP25NID nid(0x293);
    memcpy(frame.data(), P25_SYNC_BYTES, P25_SYNC_BYTES_LENGTH);
    nid.encode(frame.data(), kind == "p25a" ? P25_DUID_LDU1 : P25_DUID_LDU2);
    n = 216;
  } else if (kind == "ysf") {
    CYSFFICH fich;
    memcpy(frame.data(), YSF_SYNC_BYTES, 5);
    fich.encode(frame.data());
    n = 120;
  } else if (kind == "nxdn") {
    CNXDNLICH lich;
    lich.setRaw(0x86);
    memcpy(frame.data(), NXDN_FSW_BYTES, 3);
    lich.encode(frame.data());
    n = 48;
  } else if (kind == "dstar") {
    fwrite(DSTAR_NULL_FRAME_SYNC_BYTES + 1, 1, 12, stdout);
    for (int i = 0; i < 20; ++i)
      fwrite(DSTAR_NULL_FRAME_DATA_BYTES + 1, 1, 12, stdout);
    return 0;
  } else if (kind == "hamming") {
    DSDcc::Hamming_12_8 enc;
    for (int v = 0; v < 256; ++v) {
      unsigned char in[8]{}, out[12]{};
      for (int j = 0; j < 8; ++j)
        in[j] = (v >> (7 - j)) & 1;
      enc.encode(in, out);
      fwrite(out, 1, 12, stdout);
    }
    return 0;
  } else
    return 2;
  return fwrite(frame.data(), 1, n, stdout) == n ? 0 : 1;
}
