// Host-only, links the pinned DSDcc receiver with test-only slow-header observations without a speech codec.
#include "dsd_decoder.h"
#include <fstream>
#include <iostream>
#include <string>
int main(int argc, char **argv) {
  for (int i = 1; i < argc; ++i) {
    std::ifstream stream(argv[i], std::ios::binary);
    DSDcc::DSDDecoder decoder;
    decoder.setQuiet();
    decoder.setDecodeMode(DSDcc::DSDDecoder::DSDDecodeAuto, false);
    decoder.setDecodeMode(DSDcc::DSDDecoder::DSDDecodeDStar, true);
    unsigned char b[2];
    std::string previous;
    while (stream.read(reinterpret_cast<char *>(b), 2)) {
      decoder.run(static_cast<int16_t>(b[0] | (b[1] << 8)));
      const auto &id = decoder.getDStarDecoder().getMySign();
      if (!id.empty() && id != previous) {
        std::cout << id << "\n";
        previous = id;
      }
    }
  }
}
