// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once
#include <array>
#include <cstddef>
#include <cstdint>

namespace sdr::iq_input {
constexpr std::array<float, 256> cu8Levels() {
    std::array<float, 256> levels{};
    for (size_t n = 0; n < levels.size(); ++n)
        levels[n] = (static_cast<float>(n) - 127.5f) / 127.5f;
    return levels;
}
inline constexpr auto kCu8Levels = cu8Levels();
inline float cu8(uint8_t code) { return kCu8Levels[code]; }
// Signed wire codes are already scaled by the source backend. Preserve every
// signed-16 bit; never reduce higher-resolution input to unsigned bytes.
inline int32_t signedLe(const uint8_t* in) {
    const int32_t word = in[0] | (static_cast<int32_t>(in[1]) << 8);
    return word < 32768 ? word : word - 65536;
}
inline float cs16(int32_t code) { return code / 32768.0f; }
} // namespace sdr::iq_input
