// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once

#include <array>
#include <cstdint>

namespace zare::speech {
// Native values for the shared v2 speech contract. No Binder layout implied.
enum class Profile : uint8_t { DmrAmbe2450=1, YsfAmbe2450=2, YsfImbe4400=3, DstarAmbe2400=4 };
enum class EventKind : uint8_t { ResetAll=0, Start=1, Unit=2, End=3 };
enum class Outcome : uint8_t { Speech=0, Concealed=1, Erasure=2, Tone=3 };

struct Quality {
    uint8_t first=0, total=0;
    bool erasure=false;
};

struct Unit {
    Profile profile=Profile::DmrAmbe2450;
    std::array<uint8_t,11> bits{};
    Quality quality{};
    uint64_t token=0, ordinal=0;
};

struct Result {
    uint64_t token=0, ordinal=0;
    Outcome outcome=Outcome::Speech;
    std::array<int16_t,160> pcm{};
};

inline unsigned bit(const uint8_t* packed, unsigned n) {
    return (packed[n/8] >> (7-n%8)) & 1u;
}
inline void packBit(uint8_t* packed, unsigned n, unsigned value) {
    packed[n/8] |= (value & 1u) << (7-n%8);
}
}
