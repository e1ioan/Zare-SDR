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
// Based on librtlsdr.c of rtl-sdr (https://github.com/osmocom/rtl-sdr, v2.0.3, GPL-2.0-or-later):
// Copyright (C) 2012-2014 by Steve Markgraf <steve@steve-m.de>
// Copyright (C) 2012 by Dimitri Stolnikov <horiz0n@gmx.net>

// RTL2832U bridge: register access over platform::UsbDevice control transfers, baseband set-up,
// tuner probe, resampler, IF / direct sampling, GPIOs and EEPROM-free model detection (USB
// strings). The tuner drivers (third_party/rtl-sdr) reach the tuner through i2cWrite / i2cRead.
// All calls come from one thread at a time (the device model holds its own lock).
#pragma once

#include "core/device/rtlsdr/RtlSdrInfo.h"

#include <cstdint>
#include <memory>

namespace sdrplay {
namespace platform {
class UsbDevice;
}
namespace device {
namespace rtlsdr {

struct TunerState; // the tuner drivers' state (C structs)

class Bridge {
public:
    explicit Bridge(platform::UsbDevice &usb);
    ~Bridge();
    Bridge(const Bridge &) = delete;
    Bridge &operator=(const Bridge &) = delete;

    // The device is opened and interface 0 claimed. manufacturer / product: the USB strings
    // (the RTL-SDR Blog V4 and V4L are recognised by them). Powers the demodulator, probes the
    // tuner and initialises it. 0 = ok (an unknown tuner leaves direct sampling on, input I).
    int open(const char *manufacturer, const char *product);
    // Tuner standby, demodulator and ADCs off.
    int close();

    Tuner tuner() const { return tunerType_; }
    bool blogV4() const;
    bool blogV4L() const;
    bool checkDongleModel(const char *manufacturer, const char *product) const;
    const char *manufacturer() const { return manufact_; }
    const char *product() const { return product_; }

    int setSampleRate(std::uint32_t hz); // -22 (EINVAL) for a rate the resampler cannot make
    std::uint32_t sampleRate() const { return rate_; } // exact rate (truncated to Hz)
    double exactSampleRate() const { return exactRate_; }
    int setCenterFreq(std::uint32_t hz);
    std::uint32_t centerFreq() const { return freq_; }
    int setFreqCorrection(double ppm);
    int setTunerBandwidth(std::uint32_t hz); // 0 = the sample rate
    int setTunerGain(int tenthDb);
    int tunerGain() const { return gain_; }
    int setTunerGainMode(bool manual);
    // Gain steps of the tuner (tenths of a dB, ascending); gains may be null. Returns the count.
    int tunerGains(int *gains) const;
    int setAgcMode(bool on); // the RTL2832U's digital AGC
    int setDirectSampling(int input); // 0 off, 1 I, 2 Q
    int directSampling() const { return directSampling_; }
    int setOffsetTuning(bool on); // E4000 / FC00xx / FC2580 only
    int resetBuffer();
    int setBiasTee(bool on) { return setBiasTeeGpio(0, on); }
    int setBiasTeeGpio(int gpio, bool on);

    // Tuner driver access (rtlsdr_i2c.h).
    int i2cWrite(std::uint8_t addr, std::uint8_t *buf, int len);
    int i2cRead(std::uint8_t addr, std::uint8_t *buf, int len);
    std::uint32_t tunerClock() const;

    // Demodulator and system registers (the tuner glue and the tests use them).
    int readArray(std::uint8_t block, std::uint16_t addr, std::uint8_t *array, std::uint8_t len);
    int writeArray(std::uint8_t block, std::uint16_t addr, std::uint8_t *array, std::uint8_t len);
    std::uint16_t readReg(std::uint8_t block, std::uint16_t addr, std::uint8_t len);
    int writeReg(std::uint8_t block, std::uint16_t addr, std::uint16_t val, std::uint8_t len);
    std::uint16_t demodReadReg(std::uint8_t page, std::uint16_t addr, std::uint8_t len);
    int demodWriteReg(std::uint8_t page, std::uint16_t addr, std::uint16_t val, std::uint8_t len);
    void setGpioBit(std::uint8_t gpio, bool val);
    void setGpioOutput(std::uint8_t gpio);
    void setI2cRepeater(bool on);

    int setIfFreq(std::uint32_t hz);
    void xtalFreq(std::uint32_t *rtlHz, std::uint32_t *tunerHz) const;
    std::uint32_t bandwidth() const { return bw_; }

    // The tuner driver entry points of one tuner type.
    struct TunerIface;

private:
    void initBaseband();
    int setFir();
    int setSampleFreqCorrection(double ppm);
    std::uint8_t i2cReadReg(std::uint8_t addr, std::uint8_t reg);
    int tunerInit();
    int tunerExit();
    int tunerSetFreq(std::uint32_t hz);
    int tunerSetBw(int hz);
    int tunerSetGain(int tenthDb);
    int tunerSetGainMode(bool manual);

    platform::UsbDevice &usb_;
    std::unique_ptr<TunerState> ts_;
    char manufact_[64] = {};
    char product_[64] = {};
    std::uint32_t rate_ = 0;
    double exactRate_ = 0;
    std::uint32_t rtlXtal_ = 0;
    int fir_[16];
    int directSampling_ = 0;
    Tuner tunerType_ = Tuner::Unknown;
    std::uint32_t tunXtal_ = 0;
    std::uint32_t freq_ = 0;
    std::uint32_t bw_ = 0;
    std::uint32_t offsFreq_ = 0;
    double corr_ = 0;
    int gain_ = 0;

    friend struct TunerGlue;
};

} // namespace rtlsdr
} // namespace device
} // namespace sdrplay
