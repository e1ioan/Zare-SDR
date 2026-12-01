// Host-only producer, linked with the pinned MMDVMHost implementation.
#include "DStarHeader.h"
#include "DStarSlowData.h"
#include <algorithm>
#include <array>
#include <cstdint>
#include <cstdio>
#include <cstring>
void encodeHeader(const uint8_t *, uint8_t *);
int main(int argc, char **) {
  CDStarHeader radio;
  radio.setMyCall1((const uint8_t *)"CT1TEST ");
  radio.setMyCall2((const uint8_t *)"ZARE");
  radio.setYourCall((const uint8_t *)"CQCQCQ  ");
  radio.setRPTCall1((const uint8_t *)"CT0TESTB");
  radio.setRPTCall2((const uint8_t *)"CT0TESTG");
  radio.setRepeater(true);
  std::array<uint8_t, 42> h{}; // firmware encoder reads two padded tail bits
  radio.get(h.data());
  if (argc > 1)
    h[40] ^= 1; // Wrong PFCS, intact channel coding.
  std::array<uint8_t, 86> air{};
  encodeHeader(h.data(), air.data() + 2);
  air[0] = 0xea;
  air[1] = 0xa6;
  std::fwrite(h.data(), 1, 41, stdout);
  std::fwrite(air.data(), 1, 85, stdout);
  for (int cycle = 0; cycle < 3; ++cycle) {
    CDStarSlowData slow;
    slow.setText("ZARE DSTAR TEST 0123");
    std::array<uint8_t, 60> repeat{};
    repeat.fill(0x66);
    size_t pos = 0;
    for (int i = 0; i < 41; i += 5) {
      int size = std::min(5, 41 - i);
      repeat[pos++] = 0x50 | size;
      std::memcpy(repeat.data() + pos, h.data() + i, size);
      pos += 5;
    }
    for (int slot = 0; slot < 21; ++slot) {
      uint8_t frame[12];
      std::memcpy(frame, DSTAR_NULL_AMBE_DATA_BYTES, 9);
      if (slot == 0)
        std::memcpy(frame + 9, DSTAR_SYNC_BYTES, 3);
      else if (cycle == 1)
        for (int j = 0; j < 3; ++j)
          frame[9 + j] = repeat[(slot - 1) * 3 + j] ^ DSTAR_SCRAMBLER_BYTES[j];
      else
        slow.getSlowData(frame + 9);
      std::fwrite(frame, 1, 12, stdout);
    }
  }
}
