// SPDX-License-Identifier: GPL-3.0-or-later
// Extend the host USB emulator's transfer completions with the actual reg-7 wire stride.
// Android builds link libusb directly and never compile this fixture.
#include <libusb.h>
#include "core/device/rsp1b/Rsp1bCalc.h"
#include <atomic>
#include <cassert>
#include <array>
#include <cmath>
#include <cstdint>

extern "C" int LIBUSB_CALL rsp_mock_control_transfer(libusb_device_handle*, uint8_t, uint8_t,
    uint16_t, uint16_t, unsigned char*, uint16_t, unsigned);
extern "C" int LIBUSB_CALL rsp_mock_submit_transfer(libusb_transfer*);

namespace {
std::atomic<uint32_t> stride{252};
std::atomic<uint32_t> nextCounter{0};
std::atomic<libusb_transfer_cb_fn> downstream{nullptr};
// Control transfers run on the acquisition owner. Check the actual USB words before START.
std::array<uint32_t, 32> registers{};
uint32_t tuner0 = 0;
struct Expected { double rate; uint32_t reg7, filter; };
constexpr Expected expectedModes[] = {
    {2'000'000, 0x14, 0x0c000}, {2'048'000, 0x05, 0x0c000},
    {5'120'000, 0x94, 0x10000}, {6'144'000, 0x85, 0x14000}, {8'192'000, 0xa5, 0x18000},
};

bool validProgramming() {
    const uint32_t pll = registers[3];
    const int divider = 2 + 2 * ((pll >> 2) & 31);
    const double multiplier = ((pll >> 7) & 31) + registers[4] / 1048576.0;
    const double hz = 24'000'000.0 * multiplier / (12 * divider);
    for (const auto& mode : expectedModes) {
        if (std::abs(hz - mode.rate) < 1.0 && registers[7] == mode.reg7 &&
            (tuner0 & 0x1f000) == (mode.filter | 0x3000)) return true;
    }
    return false;
}

void LIBUSB_CALL complete(libusb_transfer* t) {
    const auto samples = stride.load();
    const auto packets = t->actual_length / 1024;
    uint32_t count = nextCounter.fetch_add(samples * packets);
    for (int i = 0; i < packets; ++i, count += samples) {
        auto* p = t->buffer + 1024 * i;
        for (int b = 0; b < 4; ++b) p[b] = uint8_t(count >> (8 * b));
    }
    t->callback = downstream.load();
    t->callback(t);
}
}

extern "C" int LIBUSB_CALL libusb_control_transfer(libusb_device_handle* handle, uint8_t type,
        uint8_t req, uint16_t value, uint16_t index, unsigned char* data, uint16_t size, unsigned timeout) {
    const int result = rsp_mock_control_transfer(handle, type, req, value, index, data, size, timeout);
    if (result == size && type == 0x40 && req == 0x43 && !validProgramming()) return LIBUSB_ERROR_IO;
    if (result == size && type == 0x40 && req == 0x41) {
        using namespace sdrplay::device::rsp1b;
        const uint32_t word = (uint32_t(index) << 8) | (value >> 8);
        const unsigned reg = value & 0x1f;
        registers[reg] = word;
        if (reg == 9 && (word & 15) == 0) tuner0 = word;
        if (reg != 7) return result;
        switch (word & kPktFmtCodingMask) {
            case kPktFmtWord16: stride = 252; break;
            case kPktFmtPacked12: stride = 336; break;
            case kPktFmtPacked10Exp: stride = 384; break;
            default: assert(false && "unexpected RSP mock packet coding");
        }
    }
    return result;
}

extern "C" int LIBUSB_CALL libusb_submit_transfer(libusb_transfer* t) {
    downstream.store(t->callback);
    t->callback = complete;
    return rsp_mock_submit_transfer(t);
}
