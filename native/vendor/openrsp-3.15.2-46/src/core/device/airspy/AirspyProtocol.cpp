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

#include "core/device/airspy/AirspyProtocol.h"

#include "platform/Usb.h"

#include <algorithm>
#include <cstring>
#include <vector>

namespace sdrplay {
namespace device {
namespace airspy {

namespace {

constexpr std::uint8_t kVendorIn = 0xc0;  // LIBUSB_ENDPOINT_IN | LIBUSB_REQUEST_TYPE_VENDOR | LIBUSB_RECIPIENT_DEVICE
constexpr std::uint8_t kVendorOut = 0x40; // LIBUSB_ENDPOINT_OUT | LIBUSB_REQUEST_TYPE_VENDOR | LIBUSB_RECIPIENT_DEVICE
constexpr std::uint32_t kMinSampleRateByValue = 1000000;
constexpr std::uint8_t kGpioPort1 = 1;
constexpr std::uint8_t kGpioPin13 = 13;
constexpr std::uint16_t kReceiverOff = 0;
constexpr std::uint16_t kReceiverRx = 1;

std::uint32_t le32(const std::uint8_t *p)
{
    return static_cast<std::uint32_t>(p[0]) | static_cast<std::uint32_t>(p[1]) << 8 |
           static_cast<std::uint32_t>(p[2]) << 16 | static_cast<std::uint32_t>(p[3]) << 24;
}

} // namespace

const std::uint8_t kLinearityVga[kGainCount] = {13, 12, 11, 11, 11, 11, 11, 10, 10, 10, 10,
                                                10, 10, 10, 10, 10, 9, 8, 7, 6, 5, 4};
const std::uint8_t kLinearityMixer[kGainCount] = {12, 12, 11, 9, 8, 7, 6, 6, 5, 0, 0, 1, 0, 0, 2, 2, 1, 1, 1, 1, 0, 0};
const std::uint8_t kLinearityLna[kGainCount] = {14, 14, 14, 13, 12, 10, 9, 9, 8, 9, 8, 6, 5, 3, 1, 0, 0, 0, 0, 0, 0, 0};
const std::uint8_t kSensitivityVga[kGainCount] = {13, 12, 11, 10, 9, 8, 7, 6, 5, 5, 5, 5, 5, 4, 4, 4, 4, 4, 4, 4, 4, 4};
const std::uint8_t kSensitivityMixer[kGainCount] = {12, 12, 12, 12, 11, 10, 10, 9, 9, 8, 7,
                                                    4, 4, 4, 3, 2, 2, 1, 0, 0, 0, 0};
const std::uint8_t kSensitivityLna[kGainCount] = {14, 14, 14, 14, 14, 14, 14, 14, 14, 13, 12,
                                                  12, 9, 9, 8, 7, 6, 5, 3, 2, 1, 0};

int Protocol::vendorIn1(std::uint8_t request, std::uint16_t index)
{
    std::uint8_t retval = 0;
    const int r = usb_.controlTransfer(kVendorIn, request, 0, index, &retval, 1, kCtrlTimeoutMs);
    return r < 1 ? kErrLibusb : kSuccess;
}

int Protocol::vendorOut(std::uint8_t request, std::uint16_t value, std::uint16_t index)
{
    const int r = usb_.controlTransfer(kVendorOut, request, value, index, nullptr, 0, kCtrlTimeoutMs);
    return r != 0 ? kErrLibusb : kSuccess;
}

int Protocol::readSampleRates(std::uint32_t *buffer, std::uint32_t len)
{
    const std::uint32_t n = len > 0 ? len : 1;
    std::vector<std::uint8_t> raw(n * 4u, 0);
    const int r = usb_.controlTransfer(kVendorIn, kReqGetSampleRates, 0, static_cast<std::uint16_t>(len), raw.data(),
                                       static_cast<std::uint16_t>(n * 4u), kCtrlTimeoutMs);
    if (r < 1) return kErrOther;
    for (std::uint32_t i = 0; i < n; ++i) buffer[i] = le32(&raw[4u * i]);
    return kSuccess;
}

int Protocol::open()
{
    std::uint32_t count = 0;
    int r = readSampleRates(&count, 0);
    if (r == kSuccess) {
        std::vector<std::uint32_t> list(count > 0 ? count : 1u, 0);
        r = readSampleRates(list.data(), count);
        if (r == kSuccess && count > 0) {
            numRates_ = static_cast<int>(std::min<std::uint32_t>(count, kMaxRates));
            std::copy(list.begin(), list.begin() + numRates_, rates_);
        } else {
            r = kErrOther;
        }
    }
    if (r != kSuccess) {
        numRates_ = 2;
        rates_[0] = kDefaultRates[0];
        rates_[1] = kDefaultRates[1];
    }
    packingSupported_ = setPacking(0) == kSuccess;

    const int board = boardIdRead(&boardId_);
    if (board != kSuccess) boardId_ = 0xff;
    if (versionStringRead(version_, sizeof version_) != kSuccess) version_[0] = '\0';
    if (partIdSerialRead(&partId_) != kSuccess) partId_ = PartIdSerial{};
    return board;
}

int Protocol::boardIdRead(std::uint8_t *value)
{
    const int r = usb_.controlTransfer(kVendorIn, kReqBoardIdRead, 0, 0, value, 1, kCtrlTimeoutMs);
    return r < 1 ? kErrLibusb : kSuccess;
}

int Protocol::versionStringRead(char *version, std::uint8_t length)
{
    constexpr int kLocal = 128;
    char local[kLocal] = {};
    const int r = usb_.controlTransfer(kVendorIn, kReqVersionStringRead, 0, 0, reinterpret_cast<std::uint8_t *>(local),
                                       kLocal - 1, kCtrlTimeoutMs);
    if (r < 0) return kErrLibusb;
    if (length == 0) return kErrInvalidParam;
    const int n = (length > kLocal ? kLocal : length) - 1;
    std::memcpy(version, local, static_cast<std::size_t>(n));
    version[n] = '\0';
    return kSuccess;
}

int Protocol::partIdSerialRead(PartIdSerial *out)
{
    std::uint8_t raw[sizeof(PartIdSerial)] = {};
    const int r = usb_.controlTransfer(kVendorIn, kReqPartIdSerialRead, 0, 0, raw, sizeof raw, kCtrlTimeoutMs);
    if (r < static_cast<int>(sizeof raw)) return kErrLibusb;
    out->partId[0] = le32(raw);
    out->partId[1] = le32(raw + 4);
    for (int i = 0; i < 4; ++i) out->serialNo[i] = le32(raw + 8 + 4 * i);
    return kSuccess;
}

int Protocol::setSampleRate(std::uint32_t samplerate)
{
    if (samplerate >= kMinSampleRateByValue) {
        for (int i = 0; i < numRates_; ++i)
            if (samplerate == rates_[i]) {
                samplerate = static_cast<std::uint32_t>(i);
                break;
            }
        if (samplerate >= kMinSampleRateByValue) samplerate = samplerate * 2 / 1000;
    }
    clearHalt(kStreamEndpoint);
    return vendorIn1(kReqSetSampleRate, static_cast<std::uint16_t>(samplerate));
}

int Protocol::setReceiverMode(std::uint16_t mode) { return vendorOut(kReqReceiverMode, mode, 0); }

int Protocol::startRx()
{
    const int r = setReceiverMode(kReceiverOff);
    if (r != kSuccess) return r;
    clearHalt(kStreamEndpoint);
    return setReceiverMode(kReceiverRx);
}

int Protocol::stopRx() { return setReceiverMode(kReceiverOff); }

int Protocol::setFreq(std::uint32_t freqHz)
{
    std::uint8_t p[4] = {static_cast<std::uint8_t>(freqHz), static_cast<std::uint8_t>(freqHz >> 8),
                         static_cast<std::uint8_t>(freqHz >> 16), static_cast<std::uint8_t>(freqHz >> 24)};
    const int r = usb_.controlTransfer(kVendorOut, kReqSetFreq, 0, 0, p, sizeof p, kCtrlTimeoutMs);
    return r < static_cast<int>(sizeof p) ? kErrLibusb : kSuccess;
}

int Protocol::setLnaGain(std::uint8_t value) { return vendorIn1(kReqSetLnaGain, value > 14 ? 14 : value); }

int Protocol::setMixerGain(std::uint8_t value) { return vendorIn1(kReqSetMixerGain, value > 15 ? 15 : value); }

int Protocol::setVgaGain(std::uint8_t value) { return vendorIn1(kReqSetVgaGain, value > 15 ? 15 : value); }

int Protocol::setLnaAgc(std::uint8_t value) { return vendorIn1(kReqSetLnaAgc, value); }

int Protocol::setMixerAgc(std::uint8_t value) { return vendorIn1(kReqSetMixerAgc, value); }

int Protocol::setGain(const std::uint8_t *vga, const std::uint8_t *mixer, const std::uint8_t *lna, std::uint8_t value)
{
    const int i = gainTableIndex(value);
    int rc = setMixerAgc(0);
    if (rc < 0) return rc;
    rc = setLnaAgc(0);
    if (rc < 0) return rc;
    rc = setVgaGain(vga[i]);
    if (rc < 0) return rc;
    rc = setMixerGain(mixer[i]);
    if (rc < 0) return rc;
    return setLnaGain(lna[i]);
}

int Protocol::setLinearityGain(std::uint8_t value)
{
    return setGain(kLinearityVga, kLinearityMixer, kLinearityLna, value);
}

int Protocol::setSensitivityGain(std::uint8_t value)
{
    return setGain(kSensitivityVga, kSensitivityMixer, kSensitivityLna, value);
}

int Protocol::setRfBias(std::uint8_t value) { return gpioWrite(kGpioPort1, kGpioPin13, value); }

int Protocol::gpioWrite(std::uint8_t port, std::uint8_t pin, std::uint8_t value)
{
    const std::uint8_t portPin = static_cast<std::uint8_t>(port << 5 | pin);
    return vendorOut(kReqGpioWrite, value, portPin);
}

int Protocol::setPacking(std::uint8_t value)
{
    const int r = vendorIn1(kReqSetPacking, value);
    if (r != kSuccess) return r;
    packing_ = value != 0;
    return kSuccess;
}

int Protocol::clearHalt(std::uint8_t endpoint) { return usb_.clearHalt(endpoint); }

} // namespace airspy
} // namespace device
} // namespace sdrplay
