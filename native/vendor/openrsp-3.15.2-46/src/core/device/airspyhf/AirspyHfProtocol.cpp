// SPDX-License-Identifier: GPL-3.0-or-later AND BSD-3-Clause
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
// Based on airspyhf.c of libairspyhf (https://github.com/airspy/airspyhf, commit 24fe8ff), whose
// notice follows:
// Copyright (c) 2013-2023, Youssef Touil <youssef@airspy.com>
// Copyright (c) 2013-2017, Ian Gilmour <ian@sdrsharp.com>
// Copyright (c) 2013-2017, Benjamin Vernoux <bvernoux@airspy.com>
// Copyright (c) 2013, Michael Ossmann <mike@ossmann.com>
// Copyright (c) 2012, Jared Boone <jared@sharebrained.com>
// All rights reserved.
// Redistribution and use in source and binary forms, with or without modification, are permitted
// provided that the following conditions are met:
//     Redistributions of source code must retain the above copyright notice, this list of
//     conditions and the following disclaimer.
//     Redistributions in binary form must reproduce the above copyright notice, this list of
//     conditions and the following disclaimer in the documentation and/or other materials provided
//     with the distribution.
//     Neither the name of Airspy HF+ nor the names of its contributors may be used to endorse or
//     promote products derived from this software without specific prior written permission.
// THIS SOFTWARE IS PROVIDED BY THE COPYRIGHT HOLDERS AND CONTRIBUTORS "AS IS" AND ANY EXPRESS OR
// IMPLIED WARRANTIES, INCLUDING, BUT NOT LIMITED TO, THE IMPLIED WARRANTIES OF MERCHANTABILITY AND
// FITNESS FOR A PARTICULAR PURPOSE ARE DISCLAIMED. IN NO EVENT SHALL THE COPYRIGHT HOLDER OR
// CONTRIBUTORS BE LIABLE FOR ANY DIRECT, INDIRECT, INCIDENTAL, SPECIAL, EXEMPLARY, OR CONSEQUENTIAL
// DAMAGES (INCLUDING, BUT NOT LIMITED TO, PROCUREMENT OF SUBSTITUTE GOODS OR SERVICES; LOSS OF USE,
// DATA, OR PROFITS; OR BUSINESS INTERRUPTION) HOWEVER CAUSED AND ON ANY THEORY OF LIABILITY, WHETHER
// IN CONTRACT, STRICT LIABILITY, OR TORT (INCLUDING NEGLIGENCE OR OTHERWISE) ARISING IN ANY WAY OUT OF
// THE USE OF THIS SOFTWARE, EVEN IF ADVISED OF THE POSSIBILITY OF SUCH DAMAGE.

#include "core/device/airspyhf/AirspyHfProtocol.h"

#include "platform/Usb.h"

#include <algorithm>
#include <cmath>
#include <cstring>

extern "C" {
#include "airspyhf_commands.h"
#include "iqbalancer.h"
}

namespace sdrplay {
namespace device {
namespace airspyhf {

namespace {

constexpr double kPi = 3.14159265358979323846;
constexpr std::uint8_t kVendorOut = 0x40; // LIBUSB_ENDPOINT_OUT | REQUEST_TYPE_VENDOR | RECIPIENT_DEVICE
constexpr std::uint8_t kVendorIn = 0xc0;
constexpr std::uint32_t kMaxSampleRateIndex = 100;
constexpr std::uint32_t kMaxAttSteps = 64;
constexpr std::uint32_t kDefaultAttSteps = 9;
constexpr float kDefaultAttIncrement = 6.0f;
constexpr std::uint32_t kCalibrationMagic = 0xA5CA71B0u;
constexpr double kDefaultIfShift = 5000;
constexpr std::uint32_t kMinZeroIfLo = 180;
constexpr std::uint32_t kMinLowIfLo = 84;
constexpr float kInitialPhase = 0.00006f;
constexpr float kInitialAmplitude = -0.0045f;

std::uint32_t le32(const std::uint8_t *p)
{
    return static_cast<std::uint32_t>(p[0]) | static_cast<std::uint32_t>(p[1]) << 8 |
           static_cast<std::uint32_t>(p[2]) << 16 | static_cast<std::uint32_t>(p[3]) << 24;
}

void multiplyComplexComplex(airspyhf_complex_float_t *a, const airspyhf_complex_float_t *b)
{
    const float re = a->re * b->re - a->im * b->im;
    a->im = a->im * b->re + a->re * b->im;
    a->re = re;
}

void multiplyComplexReal(airspyhf_complex_float_t *a, const float b)
{
    a->re *= b;
    a->im *= b;
}

void rotateComplex(airspyhf_complex_float_t *vec, const airspyhf_complex_float_t *rot)
{
    multiplyComplexComplex(vec, rot);
    const float norm = 1.99f - (vec->re * vec->re + vec->im * vec->im);
    multiplyComplexReal(vec, norm);
}

} // namespace

Protocol::Protocol(platform::UsbDevice &usb) : usb_(usb) {}

Protocol::~Protocol()
{
    if (balancer_) iq_balancer_destroy(balancer_);
}

int Protocol::vendorOut(std::uint8_t req, std::uint16_t wValue, std::uint16_t wIndex, std::uint8_t *data, std::uint16_t len)
{
    return usb_.controlTransfer(kVendorOut, req, wValue, wIndex, data, len, kTimeoutMs);
}

int Protocol::vendorIn(std::uint8_t req, std::uint16_t wValue, std::uint16_t wIndex, std::uint8_t *data, std::uint16_t len)
{
    return usb_.controlTransfer(kVendorIn, req, wValue, wIndex, data, len, kTimeoutMs);
}

// libusb_clear_halt on the endpoint.
int Protocol::clearHalt(std::uint8_t ep) { return usb_.clearHalt(ep); }

// ------------------------------------------------------------------ open

void Protocol::readRates()
{
    rates_.clear();
    arch_.clear();
    std::uint8_t cnt[4] = {};
    bool ok = vendorIn(AIRSPYHF_GET_SAMPLERATES, 0, 0, cnt, 4) >= 1;
    const std::uint32_t n = ok ? le32(cnt) : 0;
    ok = ok && n > 0 && n <= kMaxSampleRateIndex;
    if (ok) {
        std::vector<std::uint8_t> buf(n * 4);
        ok = vendorIn(AIRSPYHF_GET_SAMPLERATES, 0, static_cast<std::uint16_t>(n), buf.data(),
                      static_cast<std::uint16_t>(n * 4)) >= 1;
        if (ok) {
            for (std::uint32_t i = 0; i < n; ++i) rates_.push_back(le32(&buf[i * 4]));
            // the architecture list is n bytes, requested as n * 4
            std::vector<std::uint8_t> a(n * 4, 0);
            if (vendorIn(AIRSPYHF_GET_SAMPLERATE_ARCHITECTURES, 0, static_cast<std::uint16_t>(n), a.data(),
                         static_cast<std::uint16_t>(n * 4)) >= 1)
                arch_.assign(a.begin(), a.begin() + n);
            else
                arch_.assign(n, 0); // zero-IF for every rate
        }
    }
    if (!ok) {
        rates_.assign(1, kDefaultRate);
        arch_.assign(1, 0);
    }
    currentRate_ = rates_[0];
    lowIf_ = arch_[0];
}

void Protocol::readAttSteps()
{
    att_.clear();
    std::uint8_t cnt[4] = {};
    bool ok = vendorIn(AIRSPYHF_GET_ATT_STEPS, 0, 0, cnt, 4) >= 1;
    const std::uint32_t n = ok ? le32(cnt) : 0;
    ok = ok && n > 0 && n <= kMaxAttSteps;
    if (ok) {
        std::vector<std::uint8_t> buf(n * 4);
        ok = vendorIn(AIRSPYHF_GET_ATT_STEPS, 0, static_cast<std::uint16_t>(n), buf.data(),
                      static_cast<std::uint16_t>(n * 4)) >= 1;
        if (ok)
            for (std::uint32_t i = 0; i < n; ++i) {
                float f;
                std::memcpy(&f, &buf[i * 4], 4);
                att_.push_back(f);
            }
    }
    if (!ok) {
        // the steps of the HF+ Discovery
        att_.clear();
        for (std::uint32_t i = 0; i < kDefaultAttSteps; ++i) att_.push_back(static_cast<float>(i) * kDefaultAttIncrement);
    }
}

void Protocol::readConfig()
{
    std::uint8_t buf[256] = {};
    calibrationPpb_ = 0;
    calibrationVctcxo_ = 0;
    frontendOptions_ = 0;
    if (vendorIn(AIRSPYHF_CONFIG_READ, 0, 0, buf, sizeof buf) < static_cast<int>(sizeof buf)) return;
    if (le32(buf) != kCalibrationMagic) return;
    calibrationPpb_ = static_cast<std::int32_t>(le32(buf + 4));
    // airspyhf_set_vctcxo_calibration (16 bits), airspyhf_set_frontend_options
    const std::uint16_t vc = static_cast<std::uint16_t>(le32(buf + 8));
    calibrationVctcxo_ = vc;
    vendorOut(AIRSPYHF_SET_VCTCXO_CALIBRATION, vc, 0, nullptr, 0);
    frontendOptions_ = le32(buf + 12);
    vendorOut(AIRSPYHF_SET_FRONTEND_OPTIONS, static_cast<std::uint16_t>(frontendOptions_ & 0xffff),
              static_cast<std::uint16_t>(frontendOptions_ >> 16), nullptr, 0);
}

int Protocol::open()
{
    if (usb_.setAltSetting(0, 1) != 0) return -1;
    readRates();
    readAttSteps();
    {
        std::lock_guard<std::mutex> l(dspM_);
        freqHz_ = 0;
        freqKhz_ = 0;
        freqDeltaHz_ = 0;
        freqShift_ = 0;
        vec_ = {1.0f, 0.0f};
        optimalPoint_ = 0.0f;
        filterGain_ = 1.0f;
        enableDsp_ = 1;
    }
    readConfig();
    if (balancer_) iq_balancer_destroy(balancer_);
    balancer_ = iq_balancer_create(kInitialPhase, kInitialAmplitude);

    // airspyhf_board_partid_serialno_read
    std::uint8_t id[sizeof(airspyhf_read_partid_serialno_t)] = {};
    if (vendorIn(AIRSPYHF_GET_SERIALNO_BOARDID, 0, 0, id, sizeof id) >= static_cast<int>(sizeof id)) {
        partId_.part_id = le32(id);
        for (int i = 0; i < 4; ++i) partId_.serial_no[i] = le32(id + 4 + 4 * i);
    } else {
        partId_ = airspyhf_read_partid_serialno_t{};
    }
    // airspyhf_version_string_read
    char v[MAX_VERSION_STRING_SIZE] = {};
    std::memset(version_, 0, sizeof version_);
    if (vendorIn(AIRSPYHF_GET_VERSION_STRING, 0, 0, reinterpret_cast<std::uint8_t *>(v), MAX_VERSION_STRING_SIZE - 1) >= 0)
        std::memcpy(version_, v, sizeof version_ - 1);
    // airspyhf_get_bias_tee_count, airspyhf_get_bias_tee_name
    std::uint8_t cnt[4] = {};
    biasTees_ = vendorIn(AIRSPYHF_GET_BIAS_TEE_COUNT, 0, 0, cnt, 4) >= 4 ? static_cast<std::int32_t>(le32(cnt)) : 0;
    biasTees_ = std::clamp(biasTees_, 0, 8);
    biasTeeNames_.assign(static_cast<std::size_t>(biasTees_), std::vector<char>(MAX_NAME_STRING_SIZE, 0));
    for (int i = 0; i < biasTees_; ++i) {
        char n[MAX_NAME_STRING_SIZE] = {};
        if (vendorIn(AIRSPYHF_GET_BIAS_TEE_NAME, 0, static_cast<std::uint16_t>(i), reinterpret_cast<std::uint8_t *>(n),
                     MAX_NAME_STRING_SIZE - 1) >= 0)
            std::memcpy(biasTeeNames_[static_cast<std::size_t>(i)].data(), n, MAX_NAME_STRING_SIZE - 1);
    }
    return 0;
}

const char *Protocol::biasTeeName(int i) const
{
    return i >= 0 && i < biasTees_ ? biasTeeNames_[static_cast<std::size_t>(i)].data() : "";
}

// ------------------------------------------------------------------ settings

int Protocol::setSampleRate(std::uint32_t samplerate)
{
    if (samplerate > kMaxSampleRateIndex)
        for (std::uint32_t i = 0; i < rates_.size(); ++i)
            if (samplerate == rates_[i]) {
                samplerate = i;
                break;
            }
    if (samplerate >= rates_.size()) return -1;
    {
        std::lock_guard<std::mutex> l(dspM_);
        currentRate_ = rates_[samplerate];
        lowIf_ = arch_[samplerate];
    }
    clearHalt(kEndpoint);
    if (!lowIf_ && freqKhz_ < kMinZeroIfLo) {
        std::uint8_t buf[4] = {static_cast<std::uint8_t>(kMinZeroIfLo >> 24), static_cast<std::uint8_t>(kMinZeroIfLo >> 16),
                               static_cast<std::uint8_t>(kMinZeroIfLo >> 8), static_cast<std::uint8_t>(kMinZeroIfLo)};
        if (vendorOut(AIRSPYHF_SET_FREQ, 0, 0, buf, sizeof buf) < static_cast<int>(sizeof buf)) return -1;
        freqKhz_ = kMinZeroIfLo;
    }
    if (vendorOut(AIRSPYHF_SET_SAMPLERATE, 0, static_cast<std::uint16_t>(samplerate), nullptr, 0) != 0) return -1;
    std::uint8_t gain = 0;
    const int r = vendorIn(AIRSPYHF_GET_FILTER_GAIN, 0, 0, &gain, 1);
    {
        std::lock_guard<std::mutex> l(dspM_);
        filterGain_ = r == 1 ? std::pow(10.0f, static_cast<float>(gain) * -0.05f) : 1.0f;
    }
    setFreq(freqHz_);
    return 0;
}

int Protocol::setFreq(double freqHz)
{
    const double ifShift = (enableDsp_ && !lowIf_) ? kDefaultIfShift : 0;
    const double adjusted = freqHz * (1.0e9 + calibrationPpb_ + extraPpb_) * 1.0e-9;
    const std::uint32_t loLowKhz = lowIf_ ? kMinLowIfLo : kMinZeroIfLo;
    const std::uint32_t khz = std::max(loLowKhz, static_cast<std::uint32_t>(std::round((adjusted + ifShift) * 1e-3)));
    if (freqKhz_ != khz) {
        std::uint8_t buf[4] = {static_cast<std::uint8_t>(khz >> 24), static_cast<std::uint8_t>(khz >> 16),
                               static_cast<std::uint8_t>(khz >> 8), static_cast<std::uint8_t>(khz)};
        if (vendorOut(AIRSPYHF_SET_FREQ, 0, 0, buf, sizeof buf) < static_cast<int>(sizeof buf)) return -1;
        freqKhz_ = khz;
        if (vendorIn(AIRSPYHF_GET_FREQ_DELTA, 0, 0, buf, sizeof buf) == static_cast<int>(sizeof buf)) {
            const int raw = static_cast<int>(static_cast<std::int8_t>(buf[3])) * 65536 | (buf[2] << 8) | buf[1];
            freqDeltaHz_ = raw * 1e3 / std::ldexp(1.0, buf[0]);
        }
        std::lock_guard<std::mutex> l(dspM_);
        iq_balancer_set_optimal_point(balancer_, optimalPoint_);
    }
    std::lock_guard<std::mutex> l(dspM_);
    freqHz_ = freqHz;
    freqShift_ = adjusted - khz * 1e3 + freqDeltaHz_;
    return 0;
}

int Protocol::setCorrectionPpm(double ppm, bool retune)
{
    extraPpb_ = ppm * 1000.0;
    return retune ? setFreq(freqHz_) : 0;
}

int Protocol::setReceiverMode(bool on)
{
    return vendorOut(AIRSPYHF_RECEIVER_MODE, on ? RECEIVER_MODE_ON : RECEIVER_MODE_OFF, 0, nullptr, 0) == 0 ? 0 : -1;
}

int Protocol::start()
{
    {
        std::lock_guard<std::mutex> l(dspM_);
        vec_ = {1.0f, 0.0f};
    }
    if (setReceiverMode(false) != 0) return -1;
    clearHalt(kEndpoint);
    return setReceiverMode(true);
}

int Protocol::stop() { return setReceiverMode(false); }

int Protocol::setHfAgc(std::uint8_t on) { return vendorOut(AIRSPYHF_SET_AGC, on, 0, nullptr, 0) < 0 ? -1 : 0; }

int Protocol::setHfAgcThreshold(std::uint8_t high)
{
    return vendorOut(AIRSPYHF_SET_AGC_THRESHOLD, high, 0, nullptr, 0) < 0 ? -1 : 0;
}

int Protocol::setHfAtt(std::uint8_t index) { return vendorOut(AIRSPYHF_SET_ATT, index, 0, nullptr, 0) < 0 ? -1 : 0; }

int Protocol::setAtt(float db)
{
    std::uint16_t index = 0;
    for (std::uint32_t i = 0; i < att_.size(); ++i)
        if (att_[i] >= db) {
            index = static_cast<std::uint16_t>(i);
            break;
        }
    return vendorOut(AIRSPYHF_SET_ATT, index, 0, nullptr, 0) < 0 ? -1 : 0;
}

int Protocol::setHfLna(std::uint8_t on) { return vendorOut(AIRSPYHF_SET_LNA, on, 0, nullptr, 0) < 0 ? -1 : 0; }

int Protocol::setBiasTee(std::int8_t value)
{
    return vendorOut(AIRSPYHF_SET_BIAS_TEE, static_cast<std::uint16_t>(value), 0, nullptr, 0) < 0 ? -1 : 0;
}

void Protocol::setLibDsp(bool on)
{
    std::lock_guard<std::mutex> l(dspM_);
    enableDsp_ = on ? 1 : 0;
}

void Protocol::setOptimalIqCorrectionPoint(float w)
{
    std::lock_guard<std::mutex> l(dspM_);
    optimalPoint_ = w;
    if (balancer_) iq_balancer_set_optimal_point(balancer_, optimalPoint_);
}

// ------------------------------------------------------------------ DSP

void Protocol::convert(const std::uint8_t *raw, airspyhf_complex_float_t *dest, int count)
{
    const float scale = 1.0f / 32768;
    std::lock_guard<std::mutex> l(dspM_);
    const float conversionGain = scale * filterGain_;
    // device order per sample: im, re (int16 little-endian)
    for (int i = 0; i < count; ++i) {
        const std::int16_t im = static_cast<std::int16_t>(raw[4 * i] | raw[4 * i + 1] << 8);
        const std::int16_t re = static_cast<std::int16_t>(raw[4 * i + 2] | raw[4 * i + 3] << 8);
        dest[i].re = re * conversionGain;
        dest[i].im = im * conversionGain;
    }
    if (!enableDsp_) return;
    // zero-IF needs the IQ correction outside the device
    if (!lowIf_ && balancer_) iq_balancer_process(balancer_, dest, count, 0);
    // fine tuning
    if (freqShift_ != 0) {
        const double angle = 2.0 * kPi * freqShift_ / static_cast<double>(currentRate_);
        airspyhf_complex_float_t vec = vec_;
        airspyhf_complex_float_t rot;
        rot.re = static_cast<float>(std::cos(angle));
        rot.im = static_cast<float>(-std::sin(angle));
        for (int i = 0; i < count; ++i) {
            rotateComplex(&vec, &rot);
            multiplyComplexComplex(&dest[i], &vec);
        }
        vec_ = vec;
    }
}

} // namespace airspyhf
} // namespace device
} // namespace sdrplay
