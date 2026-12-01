// Production bounded worker, with synthetic IQ driven synchronously to force
// exact boundaries.
#include "../../app/src/main/cpp/consumers/m17_pool_consumer.h"
#include "../../native/common/iq_normalization.h"
#include <cassert>
#include <fstream>
#include <iostream>
#include <iterator>
using namespace sdr;
int main(int argc, char **argv) {
  assert(argc == 2);
  std::ifstream in(argv[1], std::ios::binary);
  std::vector<uint8_t> raw{std::istreambuf_iterator<char>(in), {}};
  assert(raw.size() > 20000 && raw.size() % 2 == 0);
  std::vector<cf32> iq;
  for (size_t i = 0; i < raw.size(); i += 2)
    iq.emplace_back(iq_input::cu8(raw[i]), iq_input::cu8(raw[i + 1]));
  M17PoolConsumer c(250000, 433000000, 0, 1);
  BlockMeta meta{};
  meta.sampleRate = 250000;
  meta.centerHz = 433000000;
  meta.generation = 3;
  meta.first = (uint64_t(1) << 44) + 127;
  meta.sourceFormat = IqFormat::CU8;
  auto push = [&](size_t start, size_t count, bool drain) {
    unsigned frames = 0;
    for (size_t i = start; i < start + count;) {
      meta.count = std::min<size_t>(397, start + count - i);
      c.process(iq.data() + i, meta);
      meta.first += meta.count;
      i += meta.count;
      M17Output o{};
      if (drain && c.read(o)) {
        assert(c.current(o.epoch) && o.frame.sample >= (uint64_t(1) << 44));
        ++frames;
      }
    }
    return frames;
  };
  c.reconfigure(meta);
  auto initial = c.epoch();
  push(0, iq.size(), false);
  M17Output o{};
  assert(c.drops.load() > 0 && !c.current(initial) && !c.read(o) &&
         c.reached(3, meta.first));
  c.gap({3, 4, {}, 0, {}, {}, true});
  meta.generation = 4;
  c.reconfigure(meta);
  assert(push(0, iq.size(), true) == 14 && !c.reached(3, meta.first));
  push(0, 25000, false);
  auto queued = c.epoch();
  c.reconfigure(meta);
  assert(!c.current(queued) && !c.read(o));
  assert(push(0, iq.size(), true) == 14);
  queued = c.epoch();
  c.retire();
  assert(!c.current(queued) && !c.read(o));
  std::cout << "PASS forced overflow, stale epoch, capture gap, large source "
               "sample origin, reconfigure, re-acquisition and retire\n";
}
