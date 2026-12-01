// SPDX-License-Identifier: GPL-3.0-or-later
#include "app/src/main/cpp/consumers/m17_pool_consumer.h"
#include "native/common/iq_normalization.h"
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <vector>

// Serialized fixture driver for the real pool consumer. Its queue is drained at
// every block.
int main(int argc, char **argv) {
  if (argc != 3)
    return 2;
  const int rate = std::atoi(argv[1]), width = std::atoi(argv[2]);
  if (width != 2 && width != 4 && width != 8)
    return 2;
  sdr::M17PoolConsumer worker(rate, 433450000, 0, 16);
  sdr::BlockMeta meta{};
  meta.sampleRate = rate;
  meta.centerHz = 433450000;
  meta.generation = 1;
  meta.sourceFormat = width == 2   ? sdr::IqFormat::CU8
                      : width == 4 ? sdr::IqFormat::CS16_LE
                                   : sdr::IqFormat::CF32_LE;
  worker.reconfigure(meta);
  unsigned char raw[997 * 8];
  sdr::cf32 samples[997];
  while ((meta.count = std::fread(raw, width, 997, stdin))) {
    for (size_t i = 0; i < meta.count; ++i) {
      const auto *p = raw + i * width;
      if (width == 2)
        samples[i] = {sdr::iq_input::cu8(p[0]), sdr::iq_input::cu8(p[1])};
      else if (width == 4)
        samples[i] = {sdr::iq_input::cs16(sdr::iq_input::signedLe(p)),
                      sdr::iq_input::cs16(sdr::iq_input::signedLe(p + 2))};
      else
        std::memcpy(&samples[i], p, 8);
    }
    worker.process(samples, meta);
    meta.first += meta.count;
    sdr::M17Output o;
    while (worker.read(o)) {
      if (!worker.current(o.epoch))
        return 3;
      std::printf("%d %d %llu ", int(o.frame.kind), o.frame.reliable,
                  (unsigned long long)o.frame.sample);
      for (auto b : o.frame.bytes)
        std::printf("%02x", b);
      std::puts("");
    }
  }
  return worker.drops || !worker.reached(1, meta.first) || std::ferror(stdin);
}
