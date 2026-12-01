// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once

#include <array>
#include <cstdint>
#include "speech_unit.h"

namespace zare::speech {
// Protocol-side result, potentially still protected. Never submit directly to
// a codec until the protocol's admission and privacy checks have succeeded.
struct HalfRate {
    std::array<uint8_t,7> bits{};
    Quality quality{};
};

// Nine MSB-first on-air bytes in DSDDMR::unpackVoice order (DMR / YSF V/D1).
HalfRate recoverAmbeHalfRate(const std::array<uint8_t,9>& air);
}
