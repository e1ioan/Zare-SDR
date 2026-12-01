// SPDX-License-Identifier: GPL-3.0-or-later
#include "../../app/src/main/cpp/consumers/framed_pool_consumer.h"
#include "../../native/common/iq_normalization.h"
#include "../../native/ysf/codec.h"
#include "../../native/ysf/modem.h"
#include "../../native/ysf/speech.h"
#include <cstdio>
#include <cstring>
#include <memory>
#include <string>

static void hex(const uint8_t *p, int n) {
  for (int i = 0; i < n; i++)
    std::printf("%02x", p[i]);
}
static void output(const ysf::Frame &f) {
  std::printf("%d %llu %d", f.kind, (unsigned long long)f.sample, f.fraction);
  if (f.kind == ysf::Accepted) {
    std::printf(" ");
    hex(f.fields.bytes.data(), 4);
    for (auto &d : f.channels.data) {
      std::printf(" ");
      if (d.size)
        hex(d.bytes.data(), d.size);
      else
        std::printf("-");
    }
    std::printf(" ");
    hex(f.payload.data(), 90);
  }
  std::puts("");
}
int main(int argc, char **argv) {
  if (argc == 2 && std::string(argv[1]) == "bits") {
    ysf::Bytes in{};
    ysf::Codec speech;
    uint64_t ordinal = 0;
    int prior = -1;
    while (std::fread(in.data(), 1, 120, stdin) == 120) {
      ysf::Fields f;
      if (!ysf::fich([&](int j) { return ysf::dibit(in.data() + 5, j); }, f))
        return 3;
      if (f.fi() != 1) {
        speech.start(1, ordinal);
        prior = -1;
        continue;
      }
      if (f.dt() == 1)
        continue;
      int family = f.dt() == 3 ? 88 : 49;
      if (prior != family)
        speech.start(1, ordinal);
      prior = family;
      std::array<uint8_t, 90> payload;
      std::copy_n(in.begin() + 30, 90, payload.begin());
      std::array<ysf::Unit, 5> units{};
      unsigned count = ysf::recoverSpeech(f, payload, 1, ordinal, units);
      ordinal += count;
      for (unsigned i = 0; i < count; i++) {
        auto &u = units[i];
        std::printf("%d ", f.dt());
        for (int n = 0; n < family; ++n)
          std::putchar('0' + zare::speech::bit(u.bits.data(), n));
        zare::speech::Result r;
        if (!speech.decode(u, r))
          return 4;
        using zare::speech::Outcome;
        bool good =
            r.outcome != Outcome::Erasure && r.outcome != Outcome::Concealed;
        std::printf(" %d %d ", good, u.quality.total);
        hex(reinterpret_cast<uint8_t *>(r.pcm.data()), sizeof(r.pcm));
        std::puts("");
      }
    }
    return 0;
  }
  if (argc != 4)
    return 2;
  int rate = std::stoi(argv[1]), off = std::stoi(argv[2]);
  std::string fmt = argv[3];
  const int width = fmt == "cu8"    ? 2
                    : fmt == "cs16" ? 4
                    : fmt == "cf32" ? 8
                                    : 0;
  if (!width)
    return 2;
  using Consumer = sdr::FramedPoolConsumer<ysf::Modem, ysf::Frame>;
  Consumer c(rate, 433000000, off, 32);
  sdr::BlockMeta meta{};
  meta.generation = 1;
  meta.centerHz = 433000000;
  meta.sampleRate = rate;
  c.reconfigure(meta);
  const int blocks[] = {137, 7, 2011, 331, 17, 2803, 3};
  int block = 0;
  std::array<uint8_t, 2803 * 8> buf{};
  std::array<sdr::cf32, 2803> iq{};
  while (size_t n =
             std::fread(buf.data(), width,
                        std::min<unsigned>(blocks[block++ % 7],
                                           sdr::input_rates::blockLimit(rate)),
                        stdin)) {
    using namespace sdr::iq_input;
    for (unsigned i = 0; i < n; i++) {
      const auto *p = buf.data() + i * width;
      if (width == 2)
        iq[i] = {cu8(p[0]), cu8(p[1])};
      else if (width == 4)
        iq[i] = {cs16(signedLe(p)), cs16(signedLe(p + 2))};
      else {
        float pair[2];
        memcpy(pair, p, 8);
        iq[i] = {pair[0], pair[1]};
      }
    }
    meta.count = n;
    c.process(iq.data(), meta);
    meta.first += n;
    sdr::FramedOutput<ysf::Frame> out;
    while (c.read(out))
      output(out.frame);
  }
  if (!c.reached(1, meta.first) || c.drops || c.skips())
    return 5;
  return 0;
}
