// SPDX-License-Identifier: GPL-3.0-or-later
#include "dmr_signalling.h"

namespace zare {
namespace {
// ETSI TS 102 361-1 D.2, Table D.2. Idle has no CRC of its own.
constexpr std::array<uint8_t,12> idleFill{
    0xff,0x83,0xdf,0x17,0x32,0x09,0x4e,0xd1,0xe7,0xcd,0x8a,0x91
};
uint32_t syndrome(uint32_t word) {
    // Systematic Hamming(17,12,3), g(x) = x^5 + x^2 + 1.
    for (int bit = 16; bit >= 5; --bit)
        if (word & (1u << bit)) word ^= 0x25u << (bit-5);
    return word;
}
bool correctRow(uint32_t& row) {
    const auto syn = syndrome(row);
    if (!syn) return true;
    for (int bit = 0; bit < 17; ++bit) {
        if (syndrome(1u << bit) == syn) {
            row ^= 1u << bit;
            return true;
        }
    }
    return false;
}
bool validShortLc(uint64_t word) {
    uint8_t crc = 0;
    for (int bit = 35; bit >= 0; --bit) {
        const bool feedback = ((crc >> 7) ^ (word >> bit)) & 1;
        crc = static_cast<uint8_t>(crc << 1);
        if (feedback) crc ^= 0x07;
    }
    return crc == 0;
}
}

void DmrSignalling::burst(const uint8_t (&air)[196], int type, int slot, int color,
                          int inputKind, uint64_t at) {
    if (slot < 0 || slot > 1 || color < 0 || color > 15 || inputKind < 0 || inputKind > 2)
        return;
    if (type != 3 && !(type == 9 && inputKind == 0)) return;
    std::array<uint8_t,12> p{};
    if (!dmrDataPayload(air,p)) return;
    if (type == 3) {
        const uint16_t received = (uint16_t(p[10]) << 8) | p[11];
        if (received != (dmrDataCrc(p.data(),10) ^ 0xa5a5)) return;
        control = {control.count+1,at,inputKind == 1 ? -1 : slot+1,color,inputKind,p};
        return;
    }
    if (p != idleFill) return;
    // One physical slot every 30 ms. Tolerate one lost same-slot observation.
    if (idle.color != color || at < idle.last || at-idle.last > 6240) {
        idle = {};
        idle.color = color;
        idle.first = at;
    }
    ++idle.count[slot];
    idle.lastBySlot[slot] = idle.last = at;
    idle.slotMask = 1 << slot;
    const int other = 1 - slot;
    // "Both idle" requires adjacent slots with the same CC, not two unrelated bursts.
    if (idle.count[other] && at-idle.lastBySlot[other] <= 1680)
        idle.slotMask |= 1 << other;
}

void DmrSignalling::cach(int lcss, int slot, unsigned bits, uint64_t at) {
    // First, continuation, continuation, last. A parser may recover a CACH from
    // the sync lookback; allow that bounded observation latency on either side.
    if (lcss == 1) {
        fragments = 0;
        for (auto& row : rows) row = 0;
    } else if (!fragments || slot == previousSlot || at <= previousAt ||
               at-previousAt < 540 || at-previousAt > 2340 ||
               lcss != (fragments == 3 ? 2 : 3)) {
        fragments = 0;
        return;
    }
    previousAt = at;
    previousSlot = slot;
    // B.2.3: transmitted column first across 4 rows, 17 bits per CACH.
    for (int i = 0; i < 17; ++i) {
        const int index = fragments*17+i;
        rows[index%4] |= ((bits >> (16-i)) & 1u) << (16-index/4);
    }
    if (++fragments != 4) return;
    fragments = 0;
    uint64_t word = 0;
    for (int r = 0; r < 3; ++r) {
        if (!correctRow(rows[r])) return;
        word = (word << 12) | (rows[r] >> 5);
    }
    // A single bad bit confined to the parity row has a unique correction.
    const auto mismatch = rows[0] ^ rows[1] ^ rows[2] ^ rows[3];
    if ((mismatch & (mismatch-1)) || !validShortLc(word)) return;
    shortLc = {shortLc.count+1,at,static_cast<uint32_t>(word >> 8)};
}
}
