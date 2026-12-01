// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once
#include "../../../../../native/ysf/frame.h"
#include "../../../../../native/dstar/symbols.h"
#include <algorithm>
#include <array>
#include <cmath>
#include <cstdint>
#include <limits>

namespace sdr::signal_id {
enum Air { P25, Nxdn48, Nxdn96, Dpmr, Dstar, Ysf, Flex, AirCount };
struct AirProfile {
  Air id;
  int baud, length, after, period, fullWidth;
  uint64_t word;
  bool binary;
};
inline constexpr AirProfile airProfiles[] = {
    {P25, 4800, 24, 33, 864, 10000, 0x5575F5FF77FF, false},
    {Nxdn48, 2400, 10, 8, 192, 6250, 0xCDF59, false},
    {Nxdn96, 4800, 10, 8, 192, 12500, 0xCDF59, false},
    {Dpmr, 2400, 12, 36, 384, 6250, 0x5FF77D, false},
    {Dstar, 4800, 24, 80, 2016, 8000, 0xAAB468, true},
    {Ysf, 4800, 20, 100, ysf::symbols, 12500, ysf::syncWord, false},
    {Flex, 1600, 64, 48, 3000, 12500, UINT64_C(0x870ca6c6aaaa78f3), true}};
inline int level(unsigned d) {
  constexpr int h[]{1, 3, -1, -3};
  return h[d & 3];
}
inline uint64_t remainder(uint64_t bits, int high, int degree, uint64_t poly) {
  for (int j = high; j >= degree; --j)
    if ((bits >> j) & 1)
      bits ^= poly << (j - degree);
  return bits;
}
struct AirHits {
  int count = 0;
  int64_t first = 0, last = 0;
  void add(int64_t t) {
    if (!count)
      first = t;
    last = t;
    ++count;
  }
};
class AirSync {
  struct Pending {
    int due = -1, last[2]{-100000, -100000};
    int64_t lastTick[2]{}, tick = 0;
    double zero = 0, scale = 1;
    int polarity = 0;
  };
  struct Lane {
    int baud = 0, phase = 0, samples = 0, symbols = 0;
    double sum = 0, dc = 0;
    uint64_t signs = 0;
    Pending ysfFrame;
    std::array<float, 512> ring{};
    std::array<Pending, AirCount> matches{};
    float at(int symbol) const { return ring[unsigned(symbol) & 511]; }
  };
  std::array<Lane, 12> lanes{};
  std::array<uint64_t, AirCount> signs{}, masks{};
  std::array<int64_t, AirCount> reported{};
  int64_t lastProof_ = -1000000;
  int width_;
  dstar::Symbols dstarSymbols_;
  unsigned dstarPhase_=0;
  float previousHz_=0;
  static int mapped(const AirProfile &p, int i) {
    return p.binary ? ((p.word >> (p.length - 1 - i)) & 1 ? -1 : 1)
                    : level((p.word >> (2 * (p.length - 1 - i))) & 3);
  }
  static unsigned slice(const Lane &l, const Pending &m, int index,
                        bool binary = false) {
    double v = (l.at(index) - m.zero) / m.scale;
    if (binary)
      return v < 0;
    return v > 2 ? 1 : v >= 0 ? 0 : v > -2 ? 2 : 3;
  }
  static bool validate(const Lane &l, const AirProfile &p, const Pending &m,
                       bool &pristine) {
    int start = l.symbols - p.after + 1;
    auto sym = [&](int j) { return slice(l, m, start + j, p.binary); };
    if (p.id == Nxdn48 || p.id == Nxdn96) {
      unsigned lich = 0;
      // LICH starts at bit 20. Its 16 PN bits are 0x082A (ETSI/NXDN whitening
      // resets per frame).
      for (int j = 0; j < 8; ++j) {
        unsigned d = sym(j) ^ ((0x082A >> (14 - 2 * j)) & 3);
        if (!(d & 1))
          return false;
        lich = lich * 2 + (d >> 1);
      }
      return (lich & 1) ==
             unsigned((lich & 0xf0) == 0x80 || (lich & 0xf0) == 0xb0);
    }
    if (p.id == P25) {
      uint64_t nid = 0;
      for (int i = 0; i < 33; ++i)
        if (i != 11)
          nid = (nid << 2) | sym(i);
      const unsigned type = (nid >> 48) & 15;
      return (type == 5 || type == 10) && (nid & 1) &&
             remainder(nid >> 1, 62, 47, UINT64_C(0xcd930bdd3b2b)) == 0;
    }
    if (p.id == Dpmr) {
      std::array<unsigned, 6> words{};
      unsigned reg = 1023;
      for (int i = 0; i < 72; ++i) {
        reg >>= 1;
        unsigned bit = (sym(i / 2) >> (1 - i % 2)) & 1;
        bit ^= reg & 1;
        reg = (reg & 511) | (((reg ^ (reg >> 4)) & 1) << 9);
        words[i % 6] |= bit << (11 - i / 6);
      }
      uint64_t info = 0;
      constexpr unsigned checks[]{0xAC8, 0xD64, 0xEB2, 0x591};
      for (unsigned w : words) {
        for (auto check : checks)
          if (__builtin_parity(w & check))
            return false;
        info = (info << 8) | (w >> 4);
      }
      return ((info >> 46) & 1) == 0 && remainder(info, 47, 7, 0x89) == 0;
    }
    if (p.id == Dstar) {
      unsigned octet = 0;
      for (int i = 0; i < 8; ++i)
        octet |= sym(72 + i) << i;
      octet ^= 0x70;
      return octet == 0x66 || (octet >> 4) == 3 || (octet >> 4) == 4 ||
             (octet >> 4) == 5 || (octet & 0xe0) == 0x80 || (octet >> 4) == 12;
    }
    if (p.id == Ysf) {
      ysf::Fields fields;
      return ysf::fich(sym, fields, &pristine);
    }
    // gr-mixalot sends the remaining inverse-A bits; multimon-ng sends bit dotting.
    unsigned trailer = 0;
    for (int i = 0; i < 16; ++i)
      trailer = (trailer << 1) | sym(i);
    if (trailer != 0x5939 && trailer != 0xaaaa)
      return false;
    unsigned word = 0;
    for (int i = 0; i < 32; ++i)
      word = (word << 1) | (sym(16 + i) ^ 1);
    if (__builtin_parity(word) || remainder(word >> 1, 30, 10, 0x769))
      return false;
    unsigned data = 0;
    for (int i = 0; i < 21; ++i)
      data |= ((word >> (31 - i)) & 1) << i;
    unsigned sum = 0;
    for (int i = 0; i <= 20; i += 4)
      sum += (data >> i) & 15;
    return (sum & 15) == 15;
  }
  bool fit(const AirProfile &p, const Lane &l, Pending &m) {
    double x = 0, y = 0, xx = 0, xy = 0;
    for (int i = 0; i < p.length; ++i) {
      double a = mapped(p, i), v = l.at(l.symbols - p.length + 1 + i);
      x += a;
      y += v;
      xx += a * a;
      xy += a * v;
    }
    const double scale = (xy - x * y / p.length) / (xx - x * x / p.length),
                 zero = (y - scale * x) / p.length;
    if (std::abs(scale) < (p.binary ? 180. : 110.) ||
        std::abs(scale) > (p.binary ? 6500. : 2000.))
      return false;
    m.scale = scale;
    m.zero = zero;
    m.polarity = scale < 0;
    for (int i = 0; i < p.length; ++i) {
      const double value = (l.at(l.symbols - p.length + 1 + i) - zero) / scale;
      if (std::abs(value - mapped(p, i)) > (p.binary ? .82 : .97))
        return false;
    }
    return true;
  }

public:
  std::array<AirHits, AirCount> hits{};
  AirHits ysfProof, dstarProof;
  explicit AirSync(int width) : width_(width) {
    for (const auto &p : airProfiles) {
      for (int j = 0; j < p.length; ++j)
        signs[p.id] = (signs[p.id] << 1) | (mapped(p, j) < 0);
      masks[p.id] = p.length == 64 ? UINT64_MAX : (UINT64_C(1) << p.length) - 1;
    }
    reset();
  }
  void reset() {
    lanes = {};
    lastProof_ = -1000000;
    ysfProof = {};
    dstarProof = {};
    dstarSymbols_.reset();
    dstarPhase_=0; previousHz_=0;
    reported.fill(-1000000);
    hits = {};
    for (int i = 0; i < 12; ++i) {
      lanes[i].baud = i < 4 ? 2400 : i < 8 ? 4800 : 1600;
      lanes[i].phase = (i % 4) * 16000;
    }
  }
  void push(double hz, int64_t tick) {
    if (width_ >= 8000) {
      // Interpolate the 64 kHz discriminator onto the receiver modem's 48 kHz clock.
      dstarPhase_ += 3;
      if (dstarPhase_ >= 4) {
        dstarPhase_ -= 4;
        dstar::Frame frame;
        const float sample = hz + (previousHz_ - hz) * (dstarPhase_ / 3.f);
        if (dstarSymbols_.push(sample, frame) && frame.hasHeader) dstarProof.add(tick);
      }
      previousHz_ = hz;
    }
    for (auto &l : lanes) {
      l.sum += hz;
      ++l.samples;
      l.phase += l.baud;
      if (l.phase < 64000)
        continue;
      l.phase -= 64000;
      double v = l.sum / l.samples;
      l.samples = 0;
      l.sum = 0;
      l.dc += (v - l.dc) * .001;
      ++l.symbols;
      l.ring[l.symbols & 511] = float(v);
      l.signs = (l.signs << 1) | (v < l.dc);
      // The cadence probe ends at FICH. Independently retain this candidate's
      // level fit until its entire data block is available within the
      // observation.
      auto &frame = l.ysfFrame;
      if (frame.due == l.symbols && frame.tick - lastProof_ > 128) {
        const int start = l.symbols - ysf::symbols + 1 + ysf::syncSymbols;
        ysf::Fields fields;
        if (ysf::fich([&](int i) { return slice(l, frame, start + i); },
                      fields)) {
          std::array<uint8_t, 90> payload{};
          for (int i = 0; i < 360; i++)
            payload[i / 4] |= slice(l, frame, start + 100 + i)
                              << (6 - 2 * (i % 4));
          if (ysf::decodeChannels(fields, payload.data()).proof()) {
            ysfProof.add(frame.tick);
            lastProof_ = frame.tick;
          }
        }
      }
      for (auto &p : airProfiles) {
        if (p.baud != l.baud || width_ < p.fullWidth)
          continue;
        auto &m = l.matches[p.id];
        bool pristine = true;
        if (m.due == l.symbols && validate(l, p, m, pristine)) {
          if (p.id == Ysf) {
            frame = m;
            frame.due = l.symbols + 360;
          }
          if (!pristine)
            continue; // Preserve the catalogue's conservative cadence-only
                      // result.
          const int pol = m.polarity, delta = l.symbols - m.last[pol];
          if (std::abs(delta - p.period) <= 1 &&
              m.tick - reported[p.id] > 128) {
            if (!hits[p.id].count && reported[p.id] < 0)
              hits[p.id].add(m.lastTick[pol]);
            hits[p.id].add(m.tick);
            reported[p.id] = m.tick;
          }
          m.last[pol] = l.symbols;
          m.lastTick[pol] = m.tick;
        }
        if (l.symbols < p.length)
          continue;
        const auto diff = (l.signs ^ signs[p.id]) & masks[p.id];
        if (diff && diff != masks[p.id])
          continue;
        if (m.due > l.symbols)
          continue;
        Pending fitResult;
        if (fit(p, l, fitResult)) {
          m.zero = fitResult.zero;
          m.scale = fitResult.scale;
          m.polarity = fitResult.polarity;
          m.due = l.symbols + p.after;
          m.tick = tick;
        }
      }
    }
  }
};
} // namespace sdr::signal_id
