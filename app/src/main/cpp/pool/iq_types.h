#pragma once

#include <complex>
#include <cstdint>
#include <optional>

namespace sdr {

using cf32 = std::complex<float>;
enum class IqFormat : int { CU8 = 1, CS16_LE = 2, CF32_LE = 3 };

// The source owns this clock. A new generation can restart or continue first.
struct InputMeta {
    uint64_t first = 0;
    uint32_t sampleRate = 0;
    int64_t centerHz = 0;
    uint32_t generation = 0;
    // Explicit boundary: there may be a loss the source clock cannot locate.
    bool discontinuity = false;
};

// A complex sample contributes one rail hit if either scalar equals a rail.
// CS16 defaults to Unknown; a backend can declare its two wire-code rails.
enum class RailKind { Unknown, CodeEndpoints, DeclaredSignedCodes };
struct RailDefinition {
    RailKind kind = RailKind::Unknown;
    int16_t low = 0;
    int16_t high = 0;
};

struct BlockMeta : InputMeta {
    uint32_t count = 0;  // complex samples, I then Q
    IqFormat sourceFormat{};
    float fullScale = 1.0f;
    RailDefinition rails{};
    uint32_t clipped = 0;  // meaningful only with known rails
};

struct SampleRange {
    uint64_t first;
    uint64_t end;  // exclusive
};

struct IqGap {
    uint32_t previousGeneration;
    uint32_t nextGeneration;
    std::optional<SampleRange> missing; // on the common generation's source clock
    uint64_t skippedBlocks;             // published blocks missed by this worker
    std::optional<uint64_t> skippedSamples;
    std::optional<uint64_t> incomingDroppedBlocks;
    bool unlocated; // at least one loss/boundary cannot be described by missing
};

}  // namespace sdr
