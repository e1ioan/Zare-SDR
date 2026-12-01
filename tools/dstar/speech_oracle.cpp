// SPDX-License-Identifier: GPL-3.0-or-later
// Run with the pin-checked DSDcc interleave arrays and unmodified mbelib frame
// decoder.
#include "../../native/dstar/codec.h"
#include "../../native/dstar/speech.h"
#include "reference_schedule.h"
#include <algorithm>
#include <fstream>
#include <iostream>
#include <stdexcept>
#include <vector>
extern "C" void mbe_setRandomState(unsigned *);
int main(int argc, char **argv) {
  if (argc != 2)
    return 1;
  std::ifstream in(argv[1], std::ios::binary);
  std::vector<uint8_t> voice((std::istreambuf_iterator<char>(in)), {});
  if (voice.size() < 1000 ||
      std::string(voice.begin(), voice.begin() + 4) != "AMBE")
    return 2;
  const uint8_t silence[] = {0x9e, 0x8d, 0x32, 0x88, 0x26,
                             0x1a, 0x3f, 0x61, 0xe8};
  for (int variant = 0; variant < 3; ++variant) {
    dstar::Codec codec;
    mbe_parms cur{}, prev{}, enh{};
    mbe_initMbeParms(&cur, &prev, &enh);
    unsigned seed = 1, changed = 0;
    const int count = variant == 1 ? 50 : int((voice.size() - 4) / 9);
    for (int i = 0; i < count; ++i) {
      uint8_t air[9];
      std::copy_n(variant == 1 ? silence : voice.data() + 4 + i * 9, 9, air);
      if (variant == 2) {
        for (int j = 0; j <= i % 5; ++j) {
          int b = (i * 7 + j * 13) % 72;
          air[b / 8] ^= 1u << (b % 8);
        }
      }
      char grid[4][24]{}, parameters[49]{}, status[64]{};
      for (int n = 0; n < 72; ++n)
        grid[dW[n]][dX[n]] = (air[n / 8] >> (n % 8)) & 1;
      std::array<short, 160> expected{};
      int first = 0, total = 0;
      mbe_setRandomState(&seed);
      mbe_processAmbe3600x2400Frame(expected.data(), &first, &total, status,
                                    grid, parameters, &cur, &prev, &enh, 3);
      mbe_setRandomState(nullptr);
      auto recovered = dstar::recover(air);
      for (int n = 0; n < 49; ++n)
        if (zare::speech::bit(recovered.bits.data(), n) !=
            unsigned(parameters[n]))
          throw std::runtime_error("parameter mismatch at unit " +
                                   std::to_string(i) + " bit " +
                                   std::to_string(n));
      if (recovered.quality.first != first || recovered.quality.total != total)
        throw std::runtime_error("correction count");
      zare::speech::Unit unit;
      unit.profile = zare::speech::Profile::DstarAmbe2400;
      std::copy(recovered.bits.begin(), recovered.bits.end(),
                unit.bits.begin());
      unit.quality = recovered.quality;
      auto result = codec.decode(unit);
      if (result.pcm != expected)
        throw std::runtime_error("PCM mismatch at unit " + std::to_string(i));
      changed += total != 0;
    }
    std::cerr << "PASS "
              << (variant == 0   ? "speech"
                  : variant == 1 ? "silence"
                                 : "damaged")
              << " units=" << count << " corrected=" << changed
              << " exact PCM samples=" << count * 160 << "\n";
  }
}
