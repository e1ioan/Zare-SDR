// SPDX-License-Identifier: GPL-3.0-or-later
// Host fixture only. Link against the pinned MMDVMHost encoder.
#include "BPTC19696.h"
#include "CRC.h"
#include "DMRDefines.h"
#include "DMRSlotType.h"
#include "RS129.h"
#include <cstdio>
#include <cstdlib>

int main(int argc, char **argv) {
  if (argc != 3)
    return 2;
  const int type = std::atoi(argv[1]);
  unsigned char bytes[12] = {0x03, 0, 0x40, 0, 0, 99, 0, 0, 12, 0, 0, 0};
  if (type == 1 || type == 2) {
    unsigned char parity[4]{};
    CRS129::encode(bytes, 9, parity);
    for (unsigned i = 0; i < 3; ++i)
      bytes[9 + i] = parity[2 - i] ^ (type == 1 ? 0x96 : 0x99);
  } else {
    CCRC::addCCITT162(bytes, 12);
    const int mask = type == 3 ? 0xa5 : 0xcc;
    bytes[10] ^= mask;
    bytes[11] ^= mask;
  }
  if (std::atoi(argv[2]))
    bytes[11] ^= 1;
  unsigned char air[33]{};
  CBPTC19696 fec;
  fec.encode(bytes, air);
  CDMRSlotType slot;
  slot.setColorCode(3);
  slot.setDataType(type);
  slot.getData(air);
  for (unsigned i = 0; i < 7; ++i)
    air[13 + i] = (air[13 + i] & ~SYNC_MASK[i]) | BS_SOURCED_DATA_SYNC[i];
  return std::fwrite(air, 1, sizeof(air), stdout) == sizeof(air) ? 0 : 1;
}
