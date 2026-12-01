#pragma once
#include <cstring>
#include <cmath>

#include "iq_types.h"
#include "../../../../../native/common/iq_normalization.h"

#include <array>
#include <cstddef>
#include <limits>

namespace sdr {

static_assert(sizeof(float) == 4 && std::numeric_limits<float>::is_iec559,
              "CF32 requires IEEE binary32");

struct ConversionResult {
    bool valid = false;
    uint32_t clipped = 0;
};

inline bool validCs16Rails(RailDefinition rails) noexcept {
    switch (rails.kind) {
        case RailKind::Unknown:
        case RailKind::CodeEndpoints:
            return rails.low == 0 && rails.high == 0;
        case RailKind::DeclaredSignedCodes:
            return rails.low < 0 && rails.high > 0;
    }
    return false;
}

inline constexpr uint32_t kMaxIqComplex = 16384;

namespace iq_detail {
inline constexpr auto& kCu8Levels = iq_input::kCu8Levels;

inline bool validBuffers(const uint8_t* in, size_t byteCount, uint32_t count,
                         const cf32* out, size_t outComplex, size_t bytesPerComplex) noexcept {
    return in && out && count > 0 && count <= kMaxIqComplex && outComplex >= count &&
           byteCount == count * bytesPerComplex;
}

inline int32_t signedLe(const uint8_t* in) noexcept {
    return iq_input::signedLe(in);
}
}  // namespace iq_detail

// Input/output must designate valid, nonoverlapping spans for the duration of
// conversion. CS16 accepts unaligned interleaved little-endian two's-complement
// bytes. The backend supplies correctly scaled signed words; no bit shifting.
inline ConversionResult convertCu8(const uint8_t* in, size_t byteCount, uint32_t count,
                                   cf32* out, size_t outComplex) noexcept {
    if (!iq_detail::validBuffers(in, byteCount, count, out, outComplex, 2)) {
        return {};
    }
    uint32_t clipped = 0;
    for (uint32_t i = 0; i < count; ++i) {
        const auto a = in[2 * i];
        const auto b = in[2 * i + 1];
        clipped += a == 0 || a == 255 || b == 0 || b == 255;
        out[i] = {iq_detail::kCu8Levels[a], iq_detail::kCu8Levels[b]};
    }
    return {true, clipped};
}

inline ConversionResult convertCs16(const uint8_t* in, size_t byteCount, uint32_t count,
                                    cf32* out, size_t outComplex,
                                    RailDefinition rails = {}) noexcept {
    if (!iq_detail::validBuffers(in, byteCount, count, out, outComplex, 4) ||
        !validCs16Rails(rails)) {
        return {};
    }
    const bool known = rails.kind != RailKind::Unknown;
    const int32_t low = rails.kind == RailKind::CodeEndpoints ? -32768 : rails.low;
    const int32_t high = rails.kind == RailKind::CodeEndpoints ? 32767 : rails.high;
    uint32_t clipped = 0;
    for (uint32_t i = 0; i < count; ++i) {
        const auto a = iq_detail::signedLe(in + 4 * i);
        const auto b = iq_detail::signedLe(in + 4 * i + 2);
        clipped += known && (a == low || a == high || b == low || b == high);
        out[i] = {iq_input::cs16(a), iq_input::cs16(b)};
    }
    return {true, clipped};
}

inline float floatLe(const uint8_t* b) noexcept {
    const uint32_t bits = uint32_t(b[0]) | uint32_t(b[1]) << 8 |
                          uint32_t(b[2]) << 16 | uint32_t(b[3]) << 24;
    float x;
    std::memcpy(&x, &bits, sizeof(x));
    return x;
}

inline ConversionResult convertCf32(const uint8_t* in, size_t bytes, uint32_t count,
                                    cf32* out, size_t capacity) noexcept {
    if (!iq_detail::validBuffers(in, bytes, count, out, capacity, 8)) return {};
    for (uint32_t n = 0; n < count; ++n) out[n] = {floatLe(in + n * 8), floatLe(in + n * 8 + 4)};
    return {true, 0};
}

}  // namespace sdr
