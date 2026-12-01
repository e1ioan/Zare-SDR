// SPDX-License-Identifier: GPL-3.0-or-later
#include "modem.h"
#include "../common/input_rates.h"

namespace m17 {
namespace {
constexpr double pi = 3.141592653589793;
} // namespace
Modem::Modem(uint32_t rate, int offset)
    : channel_(rate, offset, 4500, 5800) {
  double total = 0;
  for (int i = 0; i < 81; ++i) {
    double t = (i - 40) / 10.;
    double h =
        t == 0
            ? .5 + 2 / pi
            : (std::abs(t) == .5
                   ? .5 / std::sqrt(2.) *
                         ((1 + 2 / pi) * std::sin(pi / 2) +
                          (1 - 2 / pi) * std::cos(pi / 2))
                   : (std::sin(pi * t * .5) + 2 * t * std::cos(pi * t * 1.5)) /
                         (pi * t * (1 - 4 * t * t)));
    taps_[i] = h;
    total += h;
  }
  for (auto &x : taps_)
    x /= total;
  reset(0);
}
void Modem::reset(uint64_t origin) {
  origin_ = origin;
  tick_ = 0;
  receiving_ = tracking_ = false;
  decide_ = deadline_ = 0;
  channel_.reset();
  disc_.fill(0);
  samples_.fill(0);
  best_ = {};
}
Modem::Fit Modem::sync() const {
  constexpr uint16_t words[] = {0x55f7, 0xff5d, 0x75ff, 0x555d, 0xdf55};
  constexpr Kind kinds[] = {Link, Stream, Packet, End, Unsupported};
  float x[8], mean = 0;
  for (int i = 0; i < 8; ++i) {
    x[i] = samples_[(tick_ - 70 + 10 * i) & 255];
    mean += x[i] * .125f;
  }
  Fit best;
  for (int k = 0; k < 5; ++k) {
    float signs[8], avg = 0, cov = 0, var = 0;
    for (int i = 0; i < 8; ++i) {
      signs[i] = (words[k] & (0x8000 >> (2 * i))) ? -3.f : 3.f;
      avg += signs[i] * .125f;
    }
    for (int i = 0; i < 8; ++i) {
      cov += (x[i] - mean) * (signs[i] - avg);
      var += (signs[i] - avg) * (signs[i] - avg);
    }
    float scale = cov / var, bias = mean - scale * avg;
    if (scale < 500 || scale > 1100 || std::abs(bias) > 1800)
      continue;
    float err = 0;
    for (int i = 0; i < 8; ++i) {
      float d = (x[i] - bias) / scale - signs[i];
      err += d * d / 8;
    }
    if (err < best.error)
      best = {kinds[k], err, bias, scale, tick_};
  }
  return best;
}
void Modem::position(uint64_t tick, Frame &out) const {
  channel_.position(origin_, tick, 81, out);
}
bool Modem::push(std::complex<float> iq, Frame &out) {
  float hz;
  if (!channel_.push(iq, hz))
    return false;
  auto at = tick_ % 81;
  disc_[at] = hz;
  float y = 0;
  for (unsigned i = 0; i < 81; ++i)
    y += disc_[(at + 81 - i) % 81] * taps_[i];
  samples_[tick_ & 255] = y;
  bool emit = false;
  if (receiving_) {
    if (tick_ == nextSymbol_) {
      payload_[count_++] = (y - best_.bias) / best_.scale;
      nextSymbol_ += 10;
      if (count_ == 184) {
        if (kind_ == Unsupported) {
          out = {};
          out.kind = Unsupported;
        } else
          decode(kind_, payload_.data(), out);
        position(syncTick_, out);
        emit = true;
        receiving_ = false;
        tracking_ = true;
        deadline_ = tick_ + 2200;
        best_ = {};
      }
    }
  } else if (tick_ >= 80) {
    auto candidate = sync();
    // Once locked, correlate around the predicted next sync. Sliding across
    // the last payload and first sync can otherwise turn their overlap into
    // a convincing packet sync (observed with the OpenDMR TX).
    if (tracking_ && candidate.kind != End) {
      auto elapsed = tick_ - (deadline_ - 2200);
      int phase = int(elapsed % 1920);
      if (std::abs(phase - 80) > 7)
        candidate = {};
    }
    if (candidate.kind == End) {
      // EOT repeats every eight symbols. A single match is common in data.
      if (!tracking_ || tick_ < 160)
        candidate = {};
      else
        for (int i = 0; i < 8; ++i)
          if (std::abs(samples_[(tick_ - 150 + 10 * i) & 255] -
                       samples_[(tick_ - 70 + 10 * i) & 255]) > 900)
            candidate = {};
    }
    if (candidate.error < .32f && (!decide_ || candidate.error < best_.error)) {
      if (!decide_)
        decide_ = tick_ + 5;
      best_ = candidate;
    }
    if (decide_ && tick_ >= decide_) {
      decide_ = 0;
      kind_ = best_.kind;
      syncTick_ = best_.tick - 70;
      if (kind_ == End) {
        out = {};
        out.kind = End;
        position(syncTick_, out);
        emit = true;
        tracking_ = false;
        best_ = {};
      } else {
        receiving_ = true;
        count_ = 0;
        nextSymbol_ = best_.tick + 10;
      }
    } else if (tracking_ && tick_ > deadline_ && !decide_) {
      tracking_ = false;
      out = {};
      out.kind = Lost;
      position(tick_, out);
      emit = true;
    }
  }
  ++tick_;
  return emit;
}
} // namespace m17
