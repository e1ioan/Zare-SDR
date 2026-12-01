// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 the OpenRSP authors
//
// This file is part of OpenRSP.
//
// OpenRSP is free software: you can redistribute it and/or modify it under the terms of the
// GNU General Public License as published by the Free Software Foundation, either version 3
// of the License, or (at your option) any later version.
//
// OpenRSP is distributed in the hope that it will be useful, but WITHOUT ANY WARRANTY; without
// even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
// GNU General Public License for more details.
//
// You should have received a copy of the GNU General Public License along with OpenRSP. If
// not, see <https://www.gnu.org/licenses/>.
//
// Based on airspy.c of libairspy (https://github.com/airspy/airspyone_host, commit fc61ab6,
// BSD-3-Clause):
// Copyright (c) 2013, Michael Ossmann <mike@ossmann.com>
// Copyright (c) 2012, Jared Boone <jared@sharebrained.com>
// Copyright (c) 2014, Youssef Touil <youssef@airspy.com>
// Copyright (c) 2014, Benjamin Vernoux <bvernoux@airspy.com>
// Copyright (c) 2015, Ian Gilmour <ian@sdrsharp.com>
// All rights reserved.
//
// Redistribution and use in source and binary forms, with or without modification, are permitted
// provided that the following conditions are met:
//     Redistributions of source code must retain the above copyright notice, this list of
//     conditions and the following disclaimer.
//     Redistributions in binary form must reproduce the above copyright notice, this list of
//     conditions and the following disclaimer in the documentation and/or other materials provided
//     with the distribution.
//     Neither the name of AirSpy nor the names of its contributors may be used to endorse or
//     promote products derived from this software without specific prior written permission.
//
// THIS SOFTWARE IS PROVIDED BY THE COPYRIGHT HOLDERS AND CONTRIBUTORS "AS IS" AND ANY EXPRESS OR
// IMPLIED WARRANTIES, INCLUDING, BUT NOT LIMITED TO, THE IMPLIED WARRANTIES OF MERCHANTABILITY AND
// FITNESS FOR A PARTICULAR PURPOSE ARE DISCLAIMED. IN NO EVENT SHALL THE COPYRIGHT HOLDER OR
// CONTRIBUTORS BE LIABLE FOR ANY DIRECT, INDIRECT, INCIDENTAL, SPECIAL, EXEMPLARY, OR CONSEQUENTIAL
// DAMAGES (INCLUDING, BUT NOT LIMITED TO, PROCUREMENT OF SUBSTITUTE GOODS OR SERVICES; LOSS OF USE,
// DATA, OR PROFITS; OR BUSINESS INTERRUPTION) HOWEVER CAUSED AND ON ANY THEORY OF LIABILITY, WHETHER
// IN CONTRACT, STRICT LIABILITY, OR TORT (INCLUDING NEGLIGENCE OR OTHERWISE) ARISING IN ANY WAY OUT
// OF THE USE OF THIS SOFTWARE, EVEN IF ADVISED OF THE POSSIBILITY OF SUCH DAMAGE.

// Airspy R2 / Mini USB protocol: libairspy's vendor requests over platform::UsbDevice control
// transfers, with the request types, values, indexes, lengths and order of airspy.c (commit
// fc61ab6), its gain tables, and the stream geometry (transfer count and length, packed and
// unpacked sample formats). All calls come from one thread at a time (the device model holds its
// own lock).
#pragma once

#include <cstddef>
#include <cstdint>

namespace sdrplay {
namespace platform {
class UsbDevice;
}
namespace device {
namespace airspy {

// libairspy's result codes.
enum : int {
    kSuccess = 0,
    kErrInvalidParam = -2,
    kErrLibusb = -1000,
    kErrOther = -9999,
};

// Vendor requests (airspy_commands.h).
enum : std::uint8_t {
    kReqReceiverMode = 1,
    kReqBoardIdRead = 9,
    kReqVersionStringRead = 10,
    kReqPartIdSerialRead = 11,
    kReqSetSampleRate = 12,
    kReqSetFreq = 13,
    kReqSetLnaGain = 14,
    kReqSetMixerGain = 15,
    kReqSetVgaGain = 16,
    kReqSetLnaAgc = 17,
    kReqSetMixerAgc = 18,
    kReqGpioWrite = 21,
    kReqGetSampleRates = 25,
    kReqSetPacking = 26,
};

constexpr int kGainCount = 22;
constexpr std::uint8_t kStreamEndpoint = 0x81;
constexpr int kTransferCount = 16;
// Bulk transfer length: unpacked (16-bit samples) and 12-bit packed.
constexpr int kTransferBytesUnpacked = 262144;
constexpr int kTransferBytesPacked = 6144 * 24;
constexpr std::uint32_t kCtrlTimeoutMs = 500;
// The rate list airspy_open uses when the firmware does not send one.
constexpr std::uint32_t kDefaultRates[2] = {10000000, 2500000};
// Rates kept from the firmware's list.
constexpr int kMaxRates = 64;

struct PartIdSerial {
    std::uint32_t partId[2];
    std::uint32_t serialNo[4];
};

// libairspy's gain tables, index 0 = the highest gain.
extern const std::uint8_t kLinearityVga[kGainCount];
extern const std::uint8_t kLinearityMixer[kGainCount];
extern const std::uint8_t kLinearityLna[kGainCount];
extern const std::uint8_t kSensitivityVga[kGainCount];
extern const std::uint8_t kSensitivityMixer[kGainCount];
extern const std::uint8_t kSensitivityLna[kGainCount];

// libairspy's table index for a gain value (0 .. 21, 21 = the highest gain; larger values clamp).
constexpr int gainTableIndex(int value) { return kGainCount - 1 - (value >= kGainCount ? kGainCount - 1 : value); }

class Protocol {
public:
    explicit Protocol(platform::UsbDevice &usb) : usb_(usb) {}

    // After the interface claim, as airspy_open: GET_SAMPLERATES (the count, then the list; 10 and
    // 2.5 MS/s when the firmware does not send one) and SET_PACKING 0. Then the board ID, the
    // version string and the part ID / serial number, as airspy_info reads them. 0, or an error
    // when the device answers none of them.
    int open();

    // The firmware's rates (IQ, Hz) in its own order.
    int numRates() const { return numRates_; }
    const std::uint32_t *rates() const { return rates_; }
    std::uint8_t boardId() const { return boardId_; }
    const char *version() const { return version_; }
    const PartIdSerial &partIdSerial() const { return partId_; }
    // SET_PACKING was answered at open (firmware with 12-bit packing).
    bool packingSupported() const { return packingSupported_; }
    bool packing() const { return packing_; }
    int transferBytes() const { return packing_ ? kTransferBytesPacked : kTransferBytesUnpacked; }

    // libairspy calls, request for request.
    int readSampleRates(std::uint32_t *buffer, std::uint32_t len);
    int boardIdRead(std::uint8_t *value);
    int versionStringRead(char *version, std::uint8_t length);
    int partIdSerialRead(PartIdSerial *out);
    // airspy_set_samplerate (IQ sample types): a listed rate (Hz) by its index, any other value of
    // 1 MHz or more as twice the rate in kHz, a smaller value as the index itself. The endpoint
    // halt is cleared first.
    int setSampleRate(std::uint32_t samplerate);
    int setReceiverMode(std::uint16_t mode);
    // airspy_start_rx's requests: receiver off, endpoint halt cleared, receiver on.
    int startRx();
    // airspy_stop_rx's request: receiver off.
    int stopRx();
    int setFreq(std::uint32_t freqHz);
    int setLnaGain(std::uint8_t value);
    int setMixerGain(std::uint8_t value);
    int setVgaGain(std::uint8_t value);
    int setLnaAgc(std::uint8_t value);
    int setMixerAgc(std::uint8_t value);
    // value 0 .. 21 (clamped), 21 = the highest gain: the AGCs off, then VGA, mixer, LNA.
    int setLinearityGain(std::uint8_t value);
    int setSensitivityGain(std::uint8_t value);
    // Bias-T: GPIO port 1 pin 13.
    int setRfBias(std::uint8_t value);
    int gpioWrite(std::uint8_t port, std::uint8_t pin, std::uint8_t value);
    // SET_PACKING; the transfer length follows (transferBytes()).
    int setPacking(std::uint8_t value);
    // libusb_clear_halt on the wire: CLEAR_FEATURE(ENDPOINT_HALT) to the endpoint.
    int clearHalt(std::uint8_t endpoint);

private:
    int vendorIn1(std::uint8_t request, std::uint16_t index);
    int vendorOut(std::uint8_t request, std::uint16_t value, std::uint16_t index);
    int setGain(const std::uint8_t *vga, const std::uint8_t *mixer, const std::uint8_t *lna, std::uint8_t value);

    platform::UsbDevice &usb_;
    int numRates_ = 0;
    std::uint32_t rates_[kMaxRates] = {};
    std::uint8_t boardId_ = 0xff;
    char version_[128] = {};
    PartIdSerial partId_{};
    bool packingSupported_ = false;
    bool packing_ = false;
};

} // namespace airspy
} // namespace device
} // namespace sdrplay
