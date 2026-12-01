// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once
#include <array>
#include <cstdint>
#include "dmr_privacy.h"

namespace zare {
// Passive observations on the decoder's original 48 kHz clock, cleared at epoch boundaries.
struct DmrIdleRun {
    int color = -1, slotMask = 0;
    uint64_t first = 0, last = 0;
    std::array<uint64_t,2> count{}, lastBySlot{};
};
struct DmrControlBlock {
    uint64_t count = 0, last = 0;
    int slot = -1, color = -1, inputKind = -1;
    std::array<uint8_t,12> bytes{};
};
struct DmrShortLc {
    uint64_t count = 0, last = 0;
    uint32_t value = 0; // 4-bit opcode and 24 information bits
};
class DmrSignalling {
public:
    DmrIdleRun idle;
    DmrControlBlock control;
    DmrShortLc shortLc;
    void burst(const uint8_t (&air)[196], int type, int slot, int color, int inputKind, uint64_t at);
    void cach(int lcss, int slot, unsigned bits, uint64_t at);
private:
    uint32_t rows[4]{};
    int fragments = 0, previousSlot = -1;
    uint64_t previousAt = 0;
};
}
