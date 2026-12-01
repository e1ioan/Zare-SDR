// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once
#include "../pool/iq_types.h"
#include <algorithm>
#include <cmath>
#include "../../../../../native/common/input_rates.h"

namespace sdr::adsb_detail {
inline constexpr int64_t kCenterHz = 1090000000;
inline constexpr uint32_t kMinRate = input_rates::modeSMinimumClock;
inline constexpr double kInvSqrt2 = 0.70710678118654752440;
inline constexpr double kMaximumThresholdUnit = kInvSqrt2 / 127.5;
inline constexpr uint32_t kScannerRate = input_rates::modeSPreferredClock;
inline constexpr uint32_t channelDelay(uint32_t rate) {
    // 9.375 microseconds of FIR group delay (900 kHz passband).
    return (uint64_t(rate) * 75 + 7999999) / 8000000;
}
inline constexpr uint32_t channelTaps(uint32_t rate) { return 2 * channelDelay(rate) + 1; }
inline uint32_t scannerRate(uint32_t rate) {
    if (rate == kMinRate || rate == kScannerRate) return rate;
    for (auto target : {kScannerRate, kMinRate})
        if (rate_conversion::feasible(rate, target, channelTaps(rate))) return target;
    return 0;
}
inline bool acceptsRate(uint32_t rate) { return scannerRate(rate) != 0; }
inline bool converted(uint32_t rate, int64_t center = kCenterHz) {
    return scannerRate(rate) != rate || center != kCenterHz;
}
inline bool fits(uint32_t rate, int64_t center) {
    return acceptsRate(rate) && center > 0 &&
           std::abs(center - kCenterHz) <= int64_t(rate) / 2 - 750000;
}

// Exact segment-local FIR centres and scanner-cell edges in original IQ samples.
// Divide large scanner indices before scaling; every fraction is relative to reset.
struct WideGrid {
    const uint32_t input, p, q, delay, taps, skip, firstCenter;
    const int64_t leftTwice;
    explicit WideGrid(uint32_t rate)
        : input(rate), p(rate / std::gcd(rate, scannerRate(rate))),
          q(scannerRate(rate) / std::gcd(rate, scannerRate(rate))),
          delay(channelDelay(rate)), taps(2 * delay + 1),
          skip(((delay + 1) * q + p - 1) / p - 1),
          firstCenter((skip + 1) * p - (delay + 1) * q),
          leftTwice(2 * int64_t(firstCenter) + q - p) {}
    int64_t preamble(int64_t tick) const {
        const int64_t den = 16 * q;
        const auto rem = (tick % den) * p + 8 * leftTwice;
        return std::max<int64_t>(0, tick / den * p + (rem < 0 ? (rem - den + 1) / den : rem / den));
    }
    int64_t lastSample(int64_t tick, int us) const {
        const int64_t den = 16 * q;
        const int64_t rem = ((tick % den) * p + 8 * leftTwice) * 1000000 +
                            int64_t(us) * input * den;
        return tick / den * p + (rem + den * 1000000 - 1) / (den * 1000000) - 1;
    }
};
inline double normalizedMagnitude(const cf32& sample) {
    const double i = sample.real(), q = sample.imag();
    return std::sqrt(i * i + q * q) * kInvSqrt2;
}

// Shared by pooled IQ and the raw-IQ plugin adapter. All formats are normalized
// before this stage. State starts at zero, including after a source gap.
class Magnitude {
    const double alpha_;
    double dcI_ = 0, dcQ_ = 0;
public:
    explicit Magnitude(uint32_t rate) : alpha_(1.0 / (0.005 * rate)) {}
    void reset() { dcI_ = dcQ_ = 0; }
    double process(const cf32& sample) {
        const double i = sample.real() - dcI_, q = sample.imag() - dcQ_;
        const double value = std::sqrt(i * i + q * q) * kInvSqrt2;
        dcI_ += alpha_ * i;
        dcQ_ += alpha_ * q;
        return value;
    }
};
} // namespace sdr::adsb_detail
