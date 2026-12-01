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

// Airspy HF+ protocol and library DSP: libairspyhf's vendor requests over platform::UsbDevice
// control transfers, in libairspyhf's order and with its arguments, and its sample conversion
// (int16 to float, filter gain compensation, IQ balancer at zero-IF rates, fine tuning by a
// rotation). The flash configuration is read, never written. All control calls come from one
// thread at a time (the device model holds its own lock); convert() may run on another thread
// meanwhile.
#pragma once

#include "airspyhf.h"

#include <cstdint>
#include <mutex>
#include <vector>

struct iq_balancer_t;

namespace sdrplay {
namespace platform {
class UsbDevice;
}
namespace device {
namespace airspyhf {

class Protocol {
public:
    static constexpr int kSamplesPerTransfer = 4096;               // SAMPLES_TO_TRANSFER
    static constexpr int kTransferBytes = kSamplesPerTransfer * 4; // 16 KiB of int16 (im, re) pairs
    static constexpr int kTransfers = 16;
    static constexpr std::uint8_t kEndpoint = 0x81;
    static constexpr std::uint32_t kTimeoutMs = 500;
    static constexpr std::uint32_t kDefaultRate = 768000;

    explicit Protocol(platform::UsbDevice &usb);
    ~Protocol();
    Protocol(const Protocol &) = delete;
    Protocol &operator=(const Protocol &) = delete;

    // The device is opened with configuration 1 and interface 0 claimed. Selects alternate
    // setting 1 and reads what airspyhf_open() reads (sample rates and their architectures,
    // attenuator steps, the flash configuration: calibration, VCTCXO trim and front-end options,
    // the last two applied), then the part ID / serial number, the version string and the bias-T
    // outputs. 0 = ok; -1 when alternate setting 1 cannot be selected.
    int open();

    // airspyhf_set_samplerate: an index into rates() (or a rate of the list, above 100).
    int setSampleRate(std::uint32_t indexOrRate);
    // airspyhf_set_freq_double: the LO in kHz (IF shift and calibration applied); the remainder
    // and the device's frequency delta go to the DSP's rotation.
    int setFreq(double hz);
    // Correction on top of the stored calibration (positive: the receiver tunes higher); retunes
    // when asked to.
    int setCorrectionPpm(double ppm, bool retune = true);
    int setReceiverMode(bool on);
    // airspyhf_start's requests: receiver off, endpoint halt cleared, receiver on; the rotation
    // restarts. The caller submits the bulk transfers.
    int start();
    // airspyhf_stop's request: receiver off. The caller cancels the bulk transfers.
    int stop();
    int setHfAgc(std::uint8_t on);
    int setHfAgcThreshold(std::uint8_t high);
    int setHfAtt(std::uint8_t index);
    int setAtt(float db); // the first step of at least db
    int setHfLna(std::uint8_t on);
    int setBiasTee(std::int8_t value);
    void setLibDsp(bool on);
    void setOptimalIqCorrectionPoint(float w);

    // convert_samples: count (im, re) little-endian int16 pairs to float I/Q (full scale 1.0).
    void convert(const std::uint8_t *raw, airspyhf_complex_float_t *out, int count);

    const std::vector<std::uint32_t> &rates() const { return rates_; }
    const std::vector<std::uint8_t> &architectures() const { return arch_; }
    const std::vector<float> &attSteps() const { return att_; }
    std::uint32_t currentRate() const { return currentRate_; }
    bool lowIf() const { return lowIf_ != 0; }
    float filterGain() const { return filterGain_; }
    std::int32_t calibrationPpb() const { return calibrationPpb_; }
    std::uint32_t loKhz() const { return freqKhz_; }
    double freqShift() const { return freqShift_; }
    double freqDelta() const { return freqDeltaHz_; }
    const airspyhf_read_partid_serialno_t &partIdSerial() const { return partId_; }
    const char *version() const { return version_; }
    int biasTees() const { return biasTees_; }
    const char *biasTeeName(int i) const;

private:
    int vendorOut(std::uint8_t req, std::uint16_t wValue, std::uint16_t wIndex, std::uint8_t *data, std::uint16_t len);
    int vendorIn(std::uint8_t req, std::uint16_t wValue, std::uint16_t wIndex, std::uint8_t *data, std::uint16_t len);
    int clearHalt(std::uint8_t ep);
    void readRates();
    void readAttSteps();
    void readConfig();

    platform::UsbDevice &usb_;
    std::vector<std::uint32_t> rates_;
    std::vector<std::uint8_t> arch_;
    std::vector<float> att_;
    std::uint32_t currentRate_ = 0;
    double freqHz_ = 0;
    std::uint32_t freqKhz_ = 0;
    double freqDeltaHz_ = 0;
    double freqShift_ = 0;
    std::int32_t calibrationPpb_ = 0;
    std::int32_t calibrationVctcxo_ = 0;
    std::uint32_t frontendOptions_ = 0;
    double extraPpb_ = 0;
    float optimalPoint_ = 0;
    std::uint8_t enableDsp_ = 1;
    std::uint8_t lowIf_ = 0;
    float filterGain_ = 1.0f;
    airspyhf_complex_float_t vec_{1.0f, 0.0f};
    iq_balancer_t *balancer_ = nullptr;
    airspyhf_read_partid_serialno_t partId_{};
    char version_[MAX_VERSION_STRING_SIZE] = {};
    int biasTees_ = 0;
    std::vector<std::vector<char>> biasTeeNames_;
    std::mutex dspM_; // the DSP state: rate, architecture, gain, shift, rotation, balancer
};

} // namespace airspyhf
} // namespace device
} // namespace sdrplay
