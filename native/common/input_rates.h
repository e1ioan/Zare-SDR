// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once
#include "complex_rate_converter.h"
#include <algorithm>
#include <cstddef>
#include <cstdint>
#include <stdexcept>
namespace sdr::input_rates {
inline constexpr uint32_t channelRate = 256000, audioRate = 64000;
inline constexpr uint32_t modeSMinimumClock = 2000000, modeSPreferredClock = 2048000;
inline constexpr uint32_t maximum = rate_conversion::maxClock;
inline constexpr bool accepts(uint32_t rate) {
    const uint32_t half = (24ULL * rate + channelRate - 1) / channelRate;
    return rate_conversion::feasible(rate, channelRate, 2 * half + 1);
}
inline constexpr uint32_t vfoClock(uint32_t rate) {
    if (rate < rate_conversion::minClock || rate > maximum) return 0;
    while (rate < channelRate) rate *= 2;
    return accepts(rate) ? rate : 0;
}
#define SDR_INPUT_RATE(hz, raw, pooled) static_assert(vfoClock(hz) && (!pooled || accepts(hz)), "Declared IQ clock lacks converter support");
#include "input_rates.def"
#undef SDR_INPUT_RATE
inline constexpr bool acarsRate(uint32_t rate) { return rate >= audioRate && rate <= maximum; }
inline constexpr uint32_t fskStride(uint32_t rate) {
    uint32_t stride = std::max(1u, rate / 500000u);
    while (rate % stride) --stride;
    return stride;
}
// Keep each bounded output batch within its published ABI at every acquisition clock.
inline constexpr uint32_t blockLimit(uint32_t input, uint32_t pcmCapacity = 1024) {
    return uint32_t(std::min({uint64_t(16384), uint64_t(input) * pcmCapacity / audioRate,
                              uint64_t(8192) * fskStride(input)}));
}
inline constexpr bool integerDecimable(uint32_t input, uint32_t output) {
    return output && input >= output && input % output == 0;
}
inline constexpr uint32_t branchInput(uint32_t input, uint32_t branch) {
    return integerDecimable(input, branch) ? input : 256000;
}
// Closest integral CIC stage to 128 kHz within fixed history. Exact divisor only:
// the next rational PCM clock must never be based on a truncated sample rate.
inline uint32_t acarsFactor(uint32_t rate) {
    uint32_t best = 0; uint64_t error = UINT64_MAX;
    for (uint32_t factor = 1; factor <= 80; ++factor) {
        if (rate % factor || rate / factor < 64000) continue;
        const auto coarse = rate / factor;
        const uint64_t distance = coarse > 128000 ? coarse - 128000 : 128000 - coarse;
        if (distance < error) { best = factor; error = distance; }
    }
    if (!best) throw std::invalid_argument("Infeasible ACARS rate");
    return best;
}
}
