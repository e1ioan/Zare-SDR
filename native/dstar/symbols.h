// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once

#include "stream.h"

namespace dstar {
// Shared 48 kHz discriminator domain. Tone polarity and residual carrier are
// measured from the sync word, then tracked independently of receiver audio.
class Symbols {
  struct Match {
    float error = 1, center = 0, scale = 1;
    uint64_t tick = 0;
    bool header = false;
  };
  Stream stream_;
  std::array<float, 256> history_{};
  std::array<uint32_t, 10> signs_{};
  uint64_t tick_ = 0, decide_ = 0, firstBit_ = 0, outputTick_ = 0;
  double next_ = 0, period_ = 10, center_ = 0, scale_ = 1, level_[2]{-1, 1},
         meanSum_ = 0;
  int previous_ = 0;
  float last_ = 0, older_ = 0;
  Match best_{};
  float at(uint64_t t) const { return history_[t & 255]; }
  void consider(uint32_t word, bool header, uint64_t t);

public:
  void reset();
  bool push(float hz, Frame &out);
  uint64_t position() const { return outputTick_; }
};

inline void Symbols::reset() { *this = Symbols{}; }

inline void Symbols::consider(uint32_t word, bool header, uint64_t t) {
  auto distance = __builtin_popcount((signs_[t % 10] ^ word) & 0xffffff);
  if (std::min(distance, 24 - distance) > 2)
    return;
  float sum = 0, signedSum = 0, power = 0;
  int balance = 0;
  for (int n = 0; n < 24; ++n) {
    int sign = ((word >> (23 - n)) & 1) ? 1 : -1;
    float v = at(t - 230 + n * 10);
    sum += v;
    signedSum += sign * v;
    power += v * v;
    balance += sign;
  }
  float scale =
      (signedSum - sum * balance / 24) / (24.f - balance * balance / 24.f);
  float center = (sum - scale * balance) / 24;
  if (std::abs(scale) < 250 || std::abs(scale) > 2600 ||
      std::abs(center) > 2600)
    return;
  float error = std::max(0.f, (power - center * sum - scale * signedSum) /
                                  (24 * scale * scale));
  if (error > .45f || error >= best_.error)
    return;
  best_ = {error, center, scale, t, header};
  if (!decide_)
    decide_ = t + 8;
}

inline bool Symbols::push(float hz, Frame &out) {
  const uint64_t t = tick_++;
  const float filtered = (hz + 2 * last_ + older_) * .25f;
  older_ = last_;
  last_ = hz;
  meanSum_ += filtered - (t >= 240 ? at(t - 240) : 0);
  history_[t & 255] = filtered;
  auto &signs = signs_[t % 10];
  signs = (signs << 1) | (filtered > meanSum_ / std::min<uint64_t>(t + 1, 240));
  if (stream_.searching()) {
    if (t < 240)
      return false;
    consider(0x557650, true, t);
    consider(0xaab468, false, t);
    if (!decide_ || t < decide_)
      return false;
    stream_.acquire(best_.header);
    next_ = best_.tick + 10;
    center_ = best_.center;
    scale_ = best_.scale;
    period_ = 10;
    level_[0] = center_ - scale_;
    level_[1] = center_ + scale_;
    previous_ = 0;
    decide_ = 0;
    best_ = {};
    firstBit_ = uint64_t(next_);
    return false;
  }
  if (t < uint64_t(std::llround(next_)))
    return false;
  const double value = std::clamp((filtered - center_) / scale_, -3., 3.);
  const int sign = value >= 0 ? 1 : -1;
  // A transition's zero crossing should lie halfway between symbol centers.
  // Correct both phase and long-term clock with bounded early/late feedback.
  double correction = 0;
  if (previous_ && previous_ != sign) {
    double offset = std::clamp(sign * (at(t - 5) - center_) / scale_, -1., 1.);
    correction = -.8 * offset;
    period_ = std::clamp(period_ - .003 * offset, 9.95, 10.05);
  }
  next_ += period_ + correction;
  previous_ = sign;
  if (std::abs(value) > .40 && std::abs(value) < 2.2) {
    double &mean = level_[sign > 0];
    mean += .024 * (filtered - mean);
    center_ = (level_[0] + level_[1]) * .5;
  }
  if (!stream_.push(float(value), out))
    return false;
  // Stamp the beginning of the complete unit, not the instant the worker woke.
  const uint64_t start = firstBit_;
  firstBit_ = uint64_t(std::llround(next_));
  outputTick_ = start;
  return true;
}
} // namespace dstar
