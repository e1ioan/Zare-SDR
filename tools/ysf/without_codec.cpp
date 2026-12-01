// SPDX-License-Identifier: GPL-3.0-or-later
#include "../../native/ysf/speech.h"
#include <cassert>
#include <cstdio>

int main(int argc, char **) {
  ysf::Bytes row{};
  unsigned counts[4]{}, rows = 0;
  while (fread(row.data(), 1, row.size(), stdin) == row.size()) {
    ysf::Fields fields;
    assert(ysf::fich([&](int n) { return ysf::dibit(row.data() + 5, n); },
                     fields));
    std::array<uint8_t, 90> payload;
    std::copy_n(row.data() + 30, 90, payload.begin());
    std::array<ysf::Unit, 5> out;
    auto n = ysf::recoverSpeech(fields, payload, 1, counts[fields.dt()], out);
    counts[fields.dt()] += n;
    if (argc == 2)
      for (unsigned i = 0; i < n; ++i) {
        const auto &u = out[i];
        printf("%u %u %u %u %u ", unsigned(u.profile), unsigned(u.ordinal),
               u.quality.first, u.quality.total, u.quality.erasure);
        for (auto b : u.bits) printf("%02x", b);
        puts("");
      }
    ++rows;
  }
  assert(rows == 24 && counts[0] == 20 && counts[1] == 0 && counts[2] == 40 &&
         counts[3] == 12);
  puts("Recovery only: 24 frames, 20 V/D1, 0 DW, 40 V/D2, 12 VW intervals");
}
