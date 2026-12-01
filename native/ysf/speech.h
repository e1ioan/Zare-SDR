// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once
#include "../common/speech_unit.h"
#include "frame.h"

namespace ysf {
using zare::speech::Unit;
// Called only after FICH admission. Non-speech frames produce no intervals.
// The caller maps ordinal to the original sample clock, including the three
// data intervals preceding a VW subheader's two speech intervals.
unsigned recoverSpeech(const Fields &fields,
                       const std::array<uint8_t, 90> &payload, uint64_t token,
                       uint64_t firstOrdinal, std::array<Unit, 5> &out);
} // namespace ysf
