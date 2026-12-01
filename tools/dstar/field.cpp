// SPDX-License-Identifier: GPL-3.0-or-later
// The source captures are discriminator audio, so their ADC units require one
// gain calibration.
#include "../../app/src/main/cpp/signal_id/air_sync.h"
#include "../../native/dstar/symbols.h"
#include <algorithm>
#include <fstream>
#include <iostream>
#include <vector>
int main(int argc, char **argv) {
  for (int i = 1; i < argc; ++i) {
    std::ifstream f(argv[i], std::ios::binary);
    std::vector<int16_t> raw;
    unsigned char pair[2];
    while (f.read(reinterpret_cast<char *>(pair), 2))
      raw.push_back(int16_t(pair[0] | (pair[1] << 8)));
    if (raw.size() < 4800)
      return 2;
    auto sorted = raw;
    std::sort(sorted.begin(), sorted.end());
    int lo = sorted[sorted.size() / 10], hi = sorted[9 * sorted.size() / 10];
    const double mid = (hi + lo) * .5, scale = 2400. / (hi - lo);
    auto hz = [&](size_t n) { return (raw[n] - mid) * scale; };
    dstar::Symbols decoder;
    dstar::Frame out;
    int initial = 0, repeated = 0, voice = 0, bad = 0, eot = 0, lost = 0;
    std::string last;
    for (size_t n = 0; n < raw.size(); ++n) {
      if (!decoder.push(hz(n), out))
        continue;
      if (out.hasHeader) {
        const std::string call(out.header.begin() + 27,
                               out.header.begin() + 39);
        if (call != last) {
          std::cout << "MY [" << call << "] RPT1 ["
                    << std::string(out.header.begin() + 11,
                                   out.header.begin() + 19)
                    << "] " << std::endl;
          last = call;
        }
        if (out.kind == dstar::HeaderFound)
          ++initial;
        else
          ++repeated;
      }
      voice += out.kind == dstar::Voice;
      bad += out.kind == dstar::BadHeader;
      eot += out.kind == dstar::Eot;
      lost += out.kind == dstar::Lost;
    }
    sdr::signal_id::AirSync id(12500);
    for (size_t t = 0; t * 3 / 4 + 1 < raw.size(); ++t) {
      size_t n = t * 3 / 4;
      double w = (t * 3 % 4) * .25;
      id.push(hz(n) * (1 - w) + hz(n + 1) * w, t);
    }
    std::cout << argv[i] << " initial=" << initial << " repeated=" << repeated
              << " DV=" << voice << " PFCS_reject=" << bad << " EOT=" << eot
              << " loss=" << lost << " proofs=" << id.dstarProof.count
              << std::endl;
  }
}
