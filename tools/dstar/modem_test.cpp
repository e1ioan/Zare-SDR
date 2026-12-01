// SPDX-License-Identifier: GPL-3.0-or-later
#include "../../app/src/main/cpp/consumers/framed_pool_consumer.h"
#include "../../app/src/main/cpp/pool/iq_convert.h"
#include "../../app/src/main/cpp/signal_id/air_sync.h"
#include "../../native/dstar/modem.h"
#include <fstream>
#include <iostream>
#include <random>
#include <stdexcept>
#include <vector>
using namespace dstar;
using Bytes = std::vector<uint8_t>;
static void check(bool ok, const char *label) {
  if (!ok)
    throw std::runtime_error(label);
}
static std::vector<int> bits(const Bytes &data) {
  std::vector<int> out;
  for (auto b : data)
    for (int j = 0; j < 8; ++j)
      out.push_back((b >> j) & 1);
  return out;
}
static std::vector<double> modulation(const Bytes &wire) {
  // MMDVM firmware's fixed BT=.35, five-phase, three-symbol interpolation FIR.
  // CMSIS interpolator reads coefficients in reverse phase order.
  constexpr int taps[] = {0,     0,     0,     0,     1001, 3514, 9333, 18751,
                          28499, 32767, 28499, 18751, 9333, 3514, 1001};
  auto b = bits(wire);
  std::vector<double> dev;
  for (size_t i = 0; i < b.size(); ++i)
    for (int phase = 0; phase < 5; ++phase) {
      double v = 0;
      for (int k = 0; k < 3; ++k)
        if (i >= size_t(2 - k))
          v += (b[i - 2 + k] ? -1 : 1) * taps[4 - phase + k * 5];
      dev.push_back(v / 35000.);
    }
  return dev;
}
static std::vector<Frame> receive(const Bytes &wire, int rate, int format,
                                  int offset, float polarity, bool impair,
                                  std::vector<sdr::cf32> *capture = nullptr) {
  auto dev = modulation(wire);
  sdr::BlockMeta meta{};
  meta.generation = 1;
  meta.centerHz = 433000000;
  meta.sampleRate = rate;
  meta.sourceFormat = static_cast<sdr::IqFormat>(format + 1);
  sdr::FramedPoolConsumer<Modem, Frame> consumer(rate, meta.centerHz, offset,
                                                 32);
  consumer.reconfigure(meta);
  unsigned limit = std::min(13711u, sdr::input_rates::blockLimit(rate));
  unsigned bytesPerComplex = 2u << format;
  Bytes raw;
  raw.reserve(limit * bytesPerComplex);
  std::vector<sdr::cf32> normalized(limit);
  std::mt19937 rng(9123);
  std::normal_distribution<float> noise(0, .025f);
  double angle = .2,
         step = 24000. * (impair ? 1. + polarity * .00013 : 1.) / rate;
  std::vector<Frame> events;
  // Simulate arbitrarily split acquisition chunks with continuous RF/decoder
  // state.
  for (uint64_t n = 0; (n + 1) * step + 1 < dev.size();) {
    raw.clear();
    meta.first = 901 + n;
    int block = 1 + int(rng() % limit);
    for (int j = 0; j < block && (n + 1) * step + 1 < dev.size(); ++j, ++n) {
      double t = n * step + .31, f = t - size_t(t);
      double hz =
          offset +
          polarity * 1200 * (dev[size_t(t)] * (1 - f) + dev[size_t(t) + 1] * f);
      if (impair)
        hz += polarity * (680. + 140. * t / dev.size());
      angle = std::remainder(angle + hz * 6.283185307179586 / rate,
                             6.283185307179586);
      std::complex<float> iq(.66f * float(std::cos(angle)),
                             .66f * float(std::sin(angle)));
      if (impair)
        iq += std::complex<float>(noise(rng), noise(rng));
      for (float sample : {iq.real(), iq.imag()}) {
        unsigned word;
        if (format == 0)
          word = std::clamp(std::lround(127.5 + 127.5 * sample), 0L, 255L);
        else if (format == 1)
          word = uint16_t(
              std::clamp(std::lround(32768. * sample), -32768L, 32767L));
        else
          std::memcpy(&word, &sample, sizeof(sample));
        for (unsigned k = 0; k < bytesPerComplex / 2; ++k)
          raw.push_back((word >> (8 * k)) & 255);
      }
    }
    meta.count = raw.size() / bytesPerComplex;
    auto convert = format == 0   ? sdr::convertCu8
                   : format == 2 ? sdr::convertCf32
                                 : nullptr;
    auto result = convert ? convert(raw.data(), raw.size(), meta.count,
                                    normalized.data(), limit)
                          : sdr::convertCs16(raw.data(), raw.size(), meta.count,
                                             normalized.data(), limit);
    check(result.valid, "native normalization");
    meta.clipped = result.clipped;
    if (capture)
      capture->insert(capture->end(), normalized.begin(),
                      normalized.begin() + meta.count);
    consumer.process(normalized.data(), meta);
    sdr::FramedOutput<Frame> out;
    while (consumer.read(out)) {
      check(consumer.current(out.epoch), "pool epoch");
      events.push_back(out.frame);
    }
  }
  check(!consumer.drops && !consumer.skips(), "unexpected RF matrix drops");
  return events;
}
static Bytes file(const std::string &path) {
  std::ifstream is(path, std::ios::binary);
  return Bytes((std::istreambuf_iterator<char>(is)), {});
}
static void extras(const Bytes &v, const Bytes &bad,
                   const std::string &directory) {
  const Bytes end = {0x55, 0x55, 0x55, 0x55, 0xc8, 0x7a};
  auto wire = [&](const Bytes &f, int skip, bool terminated = true) {
    Bytes w(20, 0xaa);
    w.insert(w.end(), f.begin() + skip, f.end());
    if (terminated)
      w.insert(w.end(), end.begin(), end.end());
    w.insert(w.end(), terminated ? 20 : 4, 0);
    return w;
  };
  auto proof = [](const Bytes &w) {
    sdr::signal_id::AirSync sync(12500);
    auto dev = modulation(w);
    for (unsigned i = 0; i * 0.375 + 1 < dev.size(); ++i) {
      double t = i * .375;
      auto k = size_t(t);
      double f = t - k;
      sync.push(500 - 1200 * (dev[k] * (1 - f) + dev[k + 1] * f), i);
    }
    return std::pair<int, int>(sync.dstarProof.count,
                               sync.hits[sdr::signal_id::Dstar].count);
  };
  const int rate = 250000, offset = -17000;
  auto analyze = [&](const Bytes &w, int headers, int initial, int endings,
                     const char *label) {
    auto events = receive(w, rate, 0, offset, 1, true);
    int found = 0, started = 0, eot = 0;
    for (auto &f : events) {
      found += f.hasHeader;
      started += f.kind == HeaderFound;
      eot += f.kind == Eot;
    }
    auto [verified, sync] = proof(w);
    check(found == headers && started == initial && eot == endings &&
              verified == headers,
          label);
    std::cout << "PASS " << label << " headers=" << found
              << " proofs=" << verified << " cadence=" << sync << " EOT=" << eot
              << "\n";
    return events;
  };
  auto good = wire(v, 41);
  analyze(good, 2, 1, 1, "initial + repeated proof");
  analyze(wire(v, 126 + 12 * 5), 1, 0, 1, "late repeated header");
  analyze(wire(v, 126 + 12 * 43), 0, 0, 0, "late without repeated header");
  auto wrong = wire(bad, 41);
  analyze(wrong, 0, 0, 1, "bad PFCS");
  check(proof(wrong).second > 0, "sync-only IQ evidence");
  Bytes malformed = v;
  malformed[126 + (21 + 1) * 12 + 9] ^= 3;
  analyze(wire(malformed, 126), 0, 0, 1, "invalid repeated length");
  // Move three complete header pairs into the next cycle with one filler pair
  // between each, retaining the same independently CRC-protected 41 bytes.
  auto mixed = v;
  for (int j = 0; j < 6; ++j) {
    const int oldSlot = 21 + 13 + j, newSlot = 42 + 1 + 2 * (j / 2) * 2 + j % 2;
    for (int k = 0; k < 3; ++k) {
      mixed[126 + newSlot * 12 + 9 + k] = v[126 + oldSlot * 12 + 9 + k];
      mixed[126 + oldSlot * 12 + 9 + k] = v[126 + 20 * 12 + 9 + k];
    }
  }
  analyze(wire(mixed, 126 + 12 * 5), 1, 0, 1,
          "repeated header across sync and other slow blocks");
  auto absent = v;
  for (int cycle = 1; cycle < 3; ++cycle)
    absent[126 + cycle * 21 * 12 + 9] ^= 0xff;
  auto lost = analyze(wire(absent, 41), 1, 1, 0, "two missed markers");
  check(std::count_if(lost.begin(), lost.end(),
                      [](auto &f) { return f.kind == Lost; }) == 1,
        "single timeout");
  auto missed = v;
  missed[126 + 21 * 12 + 9] ^= 0xff;
  auto resumed =
      analyze(wire(missed, 41), 1, 1, 1, "one missed marker and reacquisition");
  check(std::count_if(resumed.begin(), resumed.end(),
                      [](auto &f) { return f.kind == Erased; }) == 21,
        "erasure span");
  Bytes slipped = good;
  auto seq = bits(slipped);
  seq.insert(seq.begin() + (20 + 85 + 21 * 12) * 8 + 40, 1);
  Bytes repacked((seq.size() + 7) / 8, 0);
  for (size_t i = 0; i < seq.size(); ++i)
    repacked[i / 8] |= seq[i] << (i % 8);
  analyze(repacked, 2, 1, 1, "one-bit frame slip");
  for (int scene = 0; scene < 5; ++scene) {
    sdr::signal_id::AirSync sync(12500);
    Symbols rx;
    std::mt19937 rng(912 + scene);
    std::normal_distribution<float> normal(0, 1700);
    uint32_t signs = 0;
    int found = 0;
    for (int n = 0; n < 64000 * 3; ++n) {
      if (n % 13 == 0)
        signs = rng();
      float hz =
          scene == 0   ? normal(rng)
          : scene == 1 ? 40 * std::sin(n * .071)
          : scene == 2 ? 2600 * std::sin(n * .039) + 700 * std::sin(n * .13)
          : scene == 3
              ? ((signs & 3) * 2.f - 3) * 640.f
              : 1200 * ((0xaab468 >> (23 - ((n * 4800 / 64000) % 24))) & 1
                            ? 1
                            : -1);
      sync.push(hz, n);
      Frame f;
      if (n % 4 && rx.push(hz, f) && f.hasHeader)
        ++found;
    }
    check(!found && !sync.dstarProof.count, "negative discriminators");
  }
  using Consumer = sdr::FramedPoolConsumer<Modem, Frame>;
  std::vector<sdr::cf32> iq;
  receive(good, rate, 0, offset, 1, true, &iq);
  auto output = [&](const char *name, const std::vector<sdr::cf32> &samples) {
    std::ofstream out(directory + "/" + name, std::ios::binary);
    for (auto z : samples)
      for (float c : {z.real(), z.imag()})
        out.put(char(std::clamp(std::lround(127.5 + 127.5 * c), 0L, 255L)));
    check(out.good(), "write IQ");
  };
  output("call.cu8", iq);
  // GPS-A on successive superframes, including its CR terminator and fill
  // bytes.
  Bytes gpsWire = good;
  auto after = gpsWire.begin() + (20 + 85 + 63 * 12);
  const std::string sentence = "$$CRCDCFB,CT1TEST-9>APDPRS,DSTAR*:!4110.00N/"
                               "00836.00W>090/012/A=000100\r";
  Bytes gps;
  for (size_t start = 0; start < sentence.size(); start += 5) {
    size_t n = std::min<size_t>(5, sentence.size() - start);
    gps.push_back(0x30 + n);
    for (size_t j = 0; j < 5; ++j)
      gps.push_back(j < n ? sentence[start + j] : 0x66);
  }
  gps.resize((gps.size() + 59) / 60 * 60, 0x66);
  Bytes gpsAir;
  for (size_t base = 0; base < gps.size(); base += 60)
    for (int slot = 0; slot < 21; ++slot) {
      auto p = v.begin() + 126;
      gpsAir.insert(gpsAir.end(), p, p + 9);
      for (int j = 0; j < 3; ++j) {
        constexpr uint8_t mask[] = {0x70, 0x4f, 0x93};
        gpsAir.push_back(slot == 0 ? v[126 + 9 + j]
                                   : gps[base + (slot - 1) * 3 + j] ^ mask[j]);
      }
    }
  gpsWire.insert(after, gpsAir.begin(), gpsAir.end());
  std::vector<sdr::cf32> positionIq;
  receive(gpsWire, rate, 0, offset, 1, true, &positionIq);
  output("gps.cu8", positionIq);
  sdr::BlockMeta meta{};
  meta.generation = 1;
  meta.sampleRate = rate;
  meta.centerHz = 433000000;
  auto submit = [&](Consumer &c, int from, int to) {
    for (int n = from; n < to;) {
      meta.first = n;
      meta.count = std::min(511, to - n);
      c.process(iq.data() + n, meta);
      n += meta.count;
    }
  };
  Consumer c(rate, meta.centerHz, offset, 100);
  c.reconfigure(meta);
  auto epoch = c.epoch();
  submit(c, 0, 12000);
  c.gap({1, 1, sdr::SampleRange{12000, 12001}, 2, 1, 3, false});
  submit(c, 12001, iq.size());
  std::vector<Frame> frames;
  sdr::FramedOutput<Frame> next;
  while (c.read(next)) {
    check(c.current(next.epoch), "current");
    frames.push_back(next.frame);
  }
  check(!c.current(epoch) && c.gaps() == 1 && c.skips() == 2 &&
            c.ingressDroppedBlocks() == 3,
        "gap counters");
  check(std::count_if(frames.begin(), frames.end(),
                      [](auto &f) { return f.hasHeader; }) == 1,
        "mid-header gap");
  check(std::all_of(
            frames.begin(), frames.end(),
            [](auto &f) { return f.kind != HeaderFound && f.sample > 12000; }),
        "source coordinates");
  Consumer seek(rate, meta.centerHz, offset, 120);
  seek.reconfigure(meta);
  submit(seek, 0, rate / 3);
  check(seek.read(next) && next.frame.kind == HeaderFound,
        "header before seek");
  auto prior = next.epoch;
  meta.generation = 2;
  seek.reconfigure(meta);
  submit(seek, rate / 3, iq.size());
  int recovered = 0;
  while (seek.read(next)) {
    check(next.generation == 2 && next.epoch != prior &&
              next.frame.sample >= unsigned(rate / 3),
          "stale frame after seek");
    recovered += next.frame.hasHeader;
  }
  check(recovered == 1 && !seek.current(prior),
        "seek resumes from a repeated header");
  Consumer small(rate, meta.centerHz, offset, 1);
  small.reconfigure(meta);
  auto old = small.epoch();
  submit(small, 0, iq.size());
  check(small.drops > 0 && !small.current(old), "queue overflow retires epoch");
  auto last = small.epoch();
  small.retire();
  check(!small.current(last) && !small.read(next), "retire");
  for (const auto &mode : {"late", "invalid", "eof"}) {
    iq.clear();
    auto w = std::string(mode) == "late"      ? wire(v, 126 + 5 * 12)
             : std::string(mode) == "invalid" ? wrong
                                              : wire(v, 41, false);
    receive(w, rate, 0, offset, 1, true, &iq);
    output((std::string(mode) + ".cu8").c_str(), iq);
  }
  std::cout << "PASS pool gap, reconfigure, retirement, overflow and five "
               "negative signals\n";
}
int main(int argc, char **argv) {
  std::ifstream is(argv[1], std::ios::binary);
  Bytes v((std::istreambuf_iterator<char>(is)), {});
  check(v.size() == 882, "MMDVM vector");
  Header h;
  std::copy_n(v.begin(), 41, h.begin());
  auto air = bits(Bytes(v.begin() + 41, v.begin() + 126));
  Metrics metrics;
  for (int i = 0; i < 660; ++i)
    metrics[i] = air[i + 20] ? 1 : -1;
  Header recovered;
  check(decodeHeader(metrics, recovered) && recovered == h,
        "independent MMDVM header");
  metrics[3] *= -1;
  metrics[510] *= -1;
  check(decodeHeader(metrics, recovered) && recovered == h, "soft Viterbi");
  Bytes w(20, 0xaa);
  w.insert(w.end(), v.begin() + 41, v.end());
  const Bytes end = {0x55, 0x55, 0x55, 0x55, 0xc8, 0x7a};
  w.insert(w.end(), end.begin(), end.end());
  w.insert(w.end(), 20, 0);
  if (argc == 5 && std::string(argv[2]) == "checks") {
    extras(v, file(argv[3]), argv[4]);
    return 0;
  }
  int rate = argc >= 3 ? std::stoi(argv[2]) : 250000;
  int format = argc >= 4 ? std::stoi(argv[3]) : 2;
  int offset = argc >= 5 ? std::stoi(argv[4]) : 0;
  auto events = receive(w, rate, format, offset, format == 1 ? -1 : 1, true);
  int hdr = 0, voice = 0, eot = 0, repeated = 0;
  for (auto &e : events) {
    if (e.hasHeader) {
      check(e.header == h, "wrong header");
      ++hdr;
      if (e.kind == Voice)
        ++repeated;
    }
    if (e.kind == Voice) {
      auto ptr = v.data() + 126 + 12 * voice;
      check(std::equal(e.bytes.begin(), e.bytes.begin() + 9, ptr),
            "72 air bits");
      ++voice;
    }
    eot += e.kind == Eot;
  }
  std::cout << rate << " format=" << format << " offset=" << offset
            << " headers=" << hdr << " voice=" << voice << " EOT=" << eot
            << std::endl;
  check(hdr == 2 && repeated == 1 && voice == 63 && eot == 1, "IQ framing");
}
