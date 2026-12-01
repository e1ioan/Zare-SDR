// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once

#include "sdrplay_api_tuner.h"
#include "core/dsp/Packet.h"
#include <array>
#include <cstdint>
#include <stdexcept>

namespace zare::rsp {
// The caller selects a supported board. The probe verifies its USB identity and endpoint.
enum class Profile { Unidentified = 0, QualifiedRsp1a = 1, QualifiedRsp1b = 2 };

struct AcquisitionMode {
    int rate;
    sdrplay_api_Bw_MHzT filter;
    int deliveredBits;
    sdrplay::dsp::PacketFormat wireFormat;
};

// Direct ADC clocks, zero IF, bulk alt 3. The displayed resolution is the precision delivered by the USB coding.
using sdrplay::dsp::PacketFormat;
inline constexpr std::array<AcquisitionMode, 5> acquisitionModes{{
    {2'000'000, sdrplay_api_BW_1_536, 14, PacketFormat::Iq14x252},
    {2'048'000, sdrplay_api_BW_1_536, 12, PacketFormat::Iq12x336},
    {5'120'000, sdrplay_api_BW_5_000, 14, PacketFormat::Iq14x252},
    {6'144'000, sdrplay_api_BW_6_000, 12, PacketFormat::Iq12x336},
    {8'192'000, sdrplay_api_BW_7_000, 10, PacketFormat::Iq10x384},
}};

inline const AcquisitionMode& acquisitionMode(int rate) {
    for (const auto& mode : acquisitionModes)
        if (mode.rate == rate) return mode;
    throw std::invalid_argument("Unsupported RSP hardware sample rate");
}

inline constexpr int64_t minCenterHz = 1'000, maxCenterHz = 2'000'000'000;
struct GainBand {
    int64_t throughHz; // inclusive upper edge
    int maxLna;
};
struct BoardLimits {
    Profile profile;
    uint16_t pid;
    std::array<GainBand, 3> bands;
    int maxLnaAt(int64_t hz) const {
        if (hz >= minCenterHz) {
            for (const auto& band : bands)
                if (hz <= band.throughHz) return band.maxLna;
        }
        throw std::invalid_argument("RSP frequency outside 1 kHz..2 GHz");
    }
};
inline constexpr std::array<BoardLimits, 2> boardLimits{{
    {Profile::QualifiedRsp1a, 0x3000, {{{59'999'999, 6}, {999'999'999, 9}, {maxCenterHz, 8}}}},
    {Profile::QualifiedRsp1b, 0x3050, {{{49'999'999, 6}, {999'999'999, 9}, {maxCenterHz, 8}}}},
}};

inline const BoardLimits& limitsFor(Profile profile) {
    for (const auto& board : boardLimits)
        if (board.profile == profile) return board;
    throw std::invalid_argument("Unidentified RSP profile");
}
}
