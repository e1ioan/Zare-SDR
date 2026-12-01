// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once
#include "../../../../../native/common/input_rates.h"
#include "../../../../../native/m17/modem.h"
#include "../consumers/adsb_wide.h"
#include "../consumers/ais_channelizer.h"
#include "../consumers/ism_fsk.h"
#include "../pool/iq_types.h"
#include "air_sync.h"
#include "balloon_probes.h"
#include "box_spectrum.h"
#include "noise_calibration.h"
#include <optional>

namespace sdr::signal_id {
constexpr unsigned Audio = input_rates::audioRate;
constexpr unsigned MaxBlock = 16384;
constexpr unsigned MaxAudio = 1025;
enum Probes { Adsb = 1, Ais = 2, M17 = 4, Rds = 8 };
struct Frontend {
  const unsigned rate, stride;
  const int64_t center, target;
  const std::complex<double> step;
  std::complex<double> oscillator{1, 0};
  rate_conversion::BoxcarCascade<std::complex<double>, 2, 32> coarse;
  rate_conversion::Converter<cf32> base, narrow;
  const NoiseCalibration noiseCalibration;
  std::optional<rate_conversion::Converter<cf32>> broadcast;
  cf32 previousMpx{};
  static constexpr unsigned LongTaps = 161;
  std::array<cf32, (LongTaps + 1) / 2> lag{};
  const unsigned activeLag;
  std::unique_ptr<BoxSpectrum> box;
  unsigned lagIndex = 0, phase = 0;
  std::unique_ptr<BalloonProbes> balloons;
  std::unique_ptr<ism_detail::FskBank> weather;
  std::unique_ptr<ism_detail::FskBatch> weatherBatch;
  AirSync air;
  cf32 previousAir{};
  const unsigned flags;
  adsb_detail::Magnitude magnitude;
  std::unique_ptr<adsb_detail::WideChannel> wide;
  std::optional<rate_conversion::Converter<cf32>> adsbPassband;
  std::unique_ptr<ais_detail::Bank> ais;
  std::unique_ptr<m17::Modem> m17modem;
  uint64_t origin = 0, scannerTick = 0, audioTick = 0;
  // One block only. Source ranges and scanner / audio origins are never wall
  // times.
  std::array<float, MaxAudio * 4> channel;
  std::array<float, 4 * MaxAudio + 4> mpx;
  std::array<double, MaxBlock> mag;
  m17::Frame frame{};
  unsigned count = 0, mpxCount = 0, magCount = 0;
  bool haveFrame = false;
  Frontend(unsigned r, int64_t c, int64_t hz, unsigned span, unsigned width,
           unsigned mask)
      : rate(r), stride(input_rates::fskStride(r)), center(c), target(hz),
        step(std::polar(1., -2 * 3.141592653589793 * double(hz - c) / r)),
        base(analysisBase(r, stride)), narrow(analysisNarrow(width)),
        noiseCalibration(width <= 40000
                             ? calibrateNoise(base.plan(), narrow.plan(), stride)
                             : NoiseCalibration{}),
        activeLag((narrow.plan().specification().length + 1) / 2), air(width),
        flags(mask), magnitude(r) {
    if (mask & 16)
      balloons = std::make_unique<BalloonProbes>(r, hz - c, span, width);
    if (mask & 32) {
      weather = std::make_unique<ism_detail::FskBank>(r, hz, span);
      weatherBatch = std::make_unique<ism_detail::FskBatch>();
    }
    if (width > 40000)
      box = std::make_unique<BoxSpectrum>(r, hz - c, width);
    if ((mask & Adsb) && adsb_detail::converted(r, c))
      wide = std::make_unique<adsb_detail::WideChannel>(
          r, adsb_detail::kCenterHz - c);
    else if ((mask & Adsb) && width < r)
      adsbPassband.emplace(rate_conversion::blackman(r, r, 65, 900000));
    if (mask & Ais)
      ais = std::make_unique<ais_detail::Bank>(r, c);
    if (mask & M17)
      m17modem = std::make_unique<m17::Modem>(Audio, 0);
    if (mask & Rds)
      broadcast.emplace(
          rate_conversion::coarse256(r, rate_conversion::Grid::Ceil));
    reset(0);
  }
  // The two CIC stages have combined group delay stride-1. The narrow
  // channel is aligned with the corresponding group-delay-compensated broad
  // channel for noise estimation (16 or 80 output samples).
  double delaySamples() const {
    return stride - 1 + 80. * stride + (activeLag - 1.) * rate / Audio;
  }
  void reset(uint64_t first) {
    origin = first;
    air.reset();
    previousAir = {};
    if (balloons)
      balloons->reset(first);
    if (weather)
      weather->reset();
    phase = 0;
    scannerTick = audioTick = 0;
    oscillator = {1, 0};
    coarse.reset(stride);
    base.reset();
    narrow.reset();
    lag.fill({});
    lagIndex = 0;
    magnitude.reset();
    if (adsbPassband)
      adsbPassband->reset();
    if (box)
      box->reset();
    if (wide)
      wide->reset();
    if (ais)
      ais->reset();
    if (m17modem)
      m17modem->reset(0);
    if (broadcast)
      broadcast->reset();
    previousMpx = {};
  }
  void process(const cf32 *iq, const BlockMeta &m) {
    count = mpxCount = magCount = 0;
    haveFrame = false;
    if (box)
      box->push(iq, m.count);
    air.hits = {};
    air.ysfProof = {};
    if (balloons)
      balloons->process(iq, m);
    if (weather)
      weather->begin(*weatherBatch);
    if (ais)
      ais->beginBlock(
          m.first); // recovery records carry absolute original-IQ ticks
    if (flags & Adsb) {
      if (wide)
        magCount = wide->process(iq, m.count, magnitude, mag.data());
      else {
        for (unsigned i = 0; i < m.count; ++i) {
          cf32 channel = iq[i];
          if (adsbPassband)
            adsbPassband->push(iq[i], channel);
          mag[i] = magnitude.process(channel);
        }
        magCount = m.count;
      }
    }
    for (unsigned i = 0; i < m.count; ++i) {
      if (ais)
        ais->push(iq[i].real(), iq[i].imag(), i);
      auto mixed = std::complex<double>(iq[i]);
      const bool rebase = (++phase & 4095) == 0;
      if (target != center) {
        mixed *= oscillator;
        oscillator *= step;
        if (rebase)
          oscillator /= std::abs(oscillator);
      }
      if (weather)
        weather->push(cf32(mixed), i, *weatherBatch);
      if (broadcast) {
        cf32 b;
        if (broadcast->push(cf32(mixed), b)) {
          auto diff = b * std::conj(previousMpx);
          previousMpx = b;
          mpx[mpxCount++] = std::atan2(diff.imag(), diff.real());
        }
      }
      std::complex<double> down;
      if (!coarse.push(mixed, down, rebase))
        continue;
      cf32 broad, selected;
      if (!base.push(cf32(down), broad))
        continue;
      narrow.push(broad, selected);
      lag[lagIndex] = broad;
      lagIndex = (lagIndex + 1) % activeLag;
      const cf32 aligned = lag[lagIndex];
      channel[4 * count] = selected.real();
      channel[4 * count + 1] = selected.imag();
      channel[4 * count + 2] = aligned.real();
      channel[4 * count + 3] = aligned.imag();
      if (flags & 64) {
        const auto delta = selected * std::conj(previousAir);
        previousAir = selected;
        air.push(std::atan2(delta.imag(), delta.real()) *
                     (Audio / 6.283185307179586),
                 audioTick + count);
      }
      if (m17modem && m17modem->push(selected, frame))
        haveFrame = true;
      ++count;
    }
    audioTick += count;
    scannerTick += magCount;
  }
};
} // namespace sdr::signal_id
