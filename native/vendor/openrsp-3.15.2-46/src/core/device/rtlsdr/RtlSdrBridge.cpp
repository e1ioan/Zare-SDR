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

#include "core/device/rtlsdr/RtlSdrBridge.h"

#include "platform/Usb.h"

#include <cerrno>
#include <cstring>

extern "C" {
#include "rtlsdr_i2c.h"
#include "tuner_e4k.h"
#include "tuner_fc0012.h"
#include "tuner_fc0013.h"
#include "tuner_fc2580.h"
#include "tuner_r82xx.h"
}

namespace sdrplay {
namespace device {
namespace rtlsdr {

struct TunerState {
    e4k_state e4k{};
    r82xx_config r82xxCfg{};
    r82xx_priv r82xx{};
};

namespace {

constexpr double twoPow(int n) { return static_cast<double>(1ULL << n); }

// FIR coefficients of the RTL2832U's decimation filter (the Windows driver's DAB / FM set): a
// symmetric 32-tap filter at the crystal rate, the outer 16 given; 8 x int8 then 8 x int12.
constexpr int kFirDefault[16] = {-54, -36, -41, -40, -32, -14, 14, 53, 101, 156, 215, 273, 327, 372, 404, 421};

constexpr std::uint32_t kDefRtlXtal = 28800000;

constexpr std::uint8_t kCtrlIn = 0xc0;  // vendor, device to host
constexpr std::uint8_t kCtrlOut = 0x40; // vendor, host to device
constexpr std::uint32_t kCtrlTimeoutMs = 300;

enum UsbReg : std::uint16_t {
    USB_SYSCTL = 0x2000,
    USB_CTRL = 0x2010,
    USB_STAT = 0x2014,
    USB_EPA_CFG = 0x2144,
    USB_EPA_CTL = 0x2148,
    USB_EPA_MAXPKT = 0x2158,
    USB_EPA_MAXPKT_2 = 0x215a,
    USB_EPA_FIFO_CFG = 0x2160,
};

enum SysReg : std::uint16_t {
    DEMOD_CTL = 0x3000,
    GPO = 0x3001,
    GPI = 0x3002,
    GPOE = 0x3003,
    GPD = 0x3004,
    SYSINTE = 0x3005,
    SYSINTS = 0x3006,
    GP_CFG0 = 0x3007,
    GP_CFG1 = 0x3008,
    SYSINTE_1 = 0x3009,
    SYSINTS_1 = 0x300a,
    DEMOD_CTL_1 = 0x300b,
    IR_SUSPEND = 0x300c,
};

enum Blocks : std::uint8_t { DEMODB = 0, USBB = 1, SYSB = 2, TUNB = 3, ROMB = 4, IRB = 5, IICB = 6 };

} // namespace

// The tuner drivers' entry points per tuner type, as librtlsdr wires them.
struct TunerGlue {
    static Bridge &b(void *dev) { return *static_cast<Bridge *>(dev); }

    static int e4000Init(void *dev)
    {
        Bridge &d = b(dev);
        d.ts_->e4k.i2c_addr = E4K_I2C_ADDR;
        d.xtalFreq(nullptr, &d.ts_->e4k.vco.fosc);
        d.ts_->e4k.rtl_dev = dev;
        return e4k_init(&d.ts_->e4k);
    }
    static int e4000Exit(void *dev) { return e4k_standby(&b(dev).ts_->e4k, 1); }
    static int e4000SetFreq(void *dev, std::uint32_t freq) { return e4k_tune_freq(&b(dev).ts_->e4k, freq); }
    static int e4000SetBw(void *dev, int bw)
    {
        e4k_state *e = &b(dev).ts_->e4k;
        int r = 0;
        r |= e4k_if_filter_bw_set(e, E4K_IF_FILTER_MIX, bw);
        r |= e4k_if_filter_bw_set(e, E4K_IF_FILTER_RC, bw);
        r |= e4k_if_filter_bw_set(e, E4K_IF_FILTER_CHAN, bw);
        return r;
    }
    static int e4000SetGain(void *dev, int gain)
    {
        e4k_state *e = &b(dev).ts_->e4k;
        const int mixgain = gain > 340 ? 12 : 4;
        const int lna = gain - mixgain * 10 < 300 ? gain - mixgain * 10 : 300;
        if (e4k_set_lna_gain(e, lna) == -EINVAL) return -1;
        if (e4k_mixer_gain_set(e, static_cast<int8_t>(mixgain)) == -EINVAL) return -1;
        return 0;
    }
    static int e4000SetGainMode(void *dev, int manual) { return e4k_enable_manual_gain(&b(dev).ts_->e4k, static_cast<uint8_t>(manual)); }

    static int fc0012Init(void *dev) { return fc0012_init(dev); }
    static int fc0012SetFreq(void *dev, std::uint32_t freq)
    {
        // V-band / U-band filter select
        b(dev).setGpioBit(6, freq > 300000000);
        return fc0012_set_params(dev, freq, 6000000);
    }
    static int fc0012SetGain(void *dev, int gain) { return fc0012_set_gain(dev, gain); }

    static int fc0013Init(void *dev) { return fc0013_init(dev); }
    static int fc0013SetFreq(void *dev, std::uint32_t freq) { return fc0013_set_params(dev, freq, 6000000); }
    static int fc0013SetGain(void *dev, int gain) { return fc0013_set_lna_gain(dev, gain); }

    static int fc2580Init(void *dev) { return fc2580_Initialize(dev); }
    static int fc2580SetFreq(void *dev, std::uint32_t freq) { return fc2580_SetRfFreqHz(dev, freq); }
    static int fc2580SetBw(void *dev, int) { return fc2580_SetBandwidthMode(dev, 1); }

    static int r820tInit(void *dev)
    {
        Bridge &d = b(dev);
        TunerState &t = *d.ts_;
        t.r82xx.rtl_dev = dev;
        if (d.tunerType_ == Tuner::R828D) {
            t.r82xxCfg.i2c_addr = R828D_I2C_ADDR;
            t.r82xxCfg.rafael_chip = CHIP_R828D;
        } else {
            t.r82xxCfg.i2c_addr = R820T_I2C_ADDR;
            t.r82xxCfg.rafael_chip = CHIP_R820T;
        }
        d.xtalFreq(nullptr, &t.r82xxCfg.xtal);
        t.r82xxCfg.max_i2c_msg_len = 8;
        t.r82xxCfg.use_predetect = 0;
        t.r82xx.cfg = &t.r82xxCfg;
        return r82xx_init(&t.r82xx);
    }
    static int r820tExit(void *dev) { return r82xx_standby(&b(dev).ts_->r82xx); }
    static int r820tSetFreq(void *dev, std::uint32_t freq) { return r82xx_set_freq(&b(dev).ts_->r82xx, freq); }
    static int r820tSetBw(void *dev, int bw)
    {
        Bridge &d = b(dev);
        const int r = r82xx_set_bandwidth(&d.ts_->r82xx, bw, d.rate_);
        if (r < 0) return r;
        const int rc = d.setIfFreq(static_cast<std::uint32_t>(r));
        if (rc) return rc;
        return d.setCenterFreq(d.freq_);
    }
    static int r820tSetGain(void *dev, int gain) { return r82xx_set_gain(&b(dev).ts_->r82xx, 1, gain); }
    static int r820tSetGainMode(void *dev, int manual) { return r82xx_set_gain(&b(dev).ts_->r82xx, manual, 0); }
};

struct Bridge::TunerIface {
    int (*init)(void *);
    int (*exit)(void *);
    int (*setFreq)(void *, std::uint32_t);
    int (*setBw)(void *, int);
    int (*setGain)(void *, int);
    int (*setGainMode)(void *, int);
};

namespace {

int zero(void *) { return 0; }
int zeroBw(void *, int) { return 0; }
int zeroGain(void *, int) { return 0; }

// Indexed by Tuner.
const Bridge::TunerIface *tunerIface(Tuner t)
{
    using G = TunerGlue;
    static const Bridge::TunerIface kTuners[] = {
        {nullptr, nullptr, nullptr, nullptr, nullptr, nullptr},
        {G::e4000Init, G::e4000Exit, G::e4000SetFreq, G::e4000SetBw, G::e4000SetGain, G::e4000SetGainMode},
        {G::fc0012Init, zero, G::fc0012SetFreq, zeroBw, G::fc0012SetGain, zeroGain},
        {G::fc0013Init, zero, G::fc0013SetFreq, zeroBw, G::fc0013SetGain, nullptr},
        {G::fc2580Init, zero, G::fc2580SetFreq, G::fc2580SetBw, zeroGain, zeroGain},
        {G::r820tInit, G::r820tExit, G::r820tSetFreq, G::r820tSetBw, G::r820tSetGain, G::r820tSetGainMode},
        {G::r820tInit, G::r820tExit, G::r820tSetFreq, G::r820tSetBw, G::r820tSetGain, G::r820tSetGainMode},
    };
    return &kTuners[static_cast<int>(t)];
}

} // namespace

Bridge::Bridge(platform::UsbDevice &usb) : usb_(usb), ts_(new TunerState)
{
    std::memcpy(fir_, kFirDefault, sizeof fir_);
}

Bridge::~Bridge() = default;

// ------------------------------------------------------------------ register access

int Bridge::readArray(std::uint8_t block, std::uint16_t addr, std::uint8_t *array, std::uint8_t len)
{
    const std::uint16_t index = static_cast<std::uint16_t>(block << 8);
    return usb_.controlTransfer(kCtrlIn, 0, addr, index, array, len, kCtrlTimeoutMs);
}

int Bridge::writeArray(std::uint8_t block, std::uint16_t addr, std::uint8_t *array, std::uint8_t len)
{
    const std::uint16_t index = static_cast<std::uint16_t>((block << 8) | 0x10);
    return usb_.controlTransfer(kCtrlOut, 0, addr, index, array, len, kCtrlTimeoutMs);
}

std::uint8_t Bridge::i2cReadReg(std::uint8_t addr, std::uint8_t reg)
{
    std::uint8_t data = 0;
    writeArray(IICB, addr, &reg, 1);
    readArray(IICB, addr, &data, 1);
    return data;
}

int Bridge::i2cWrite(std::uint8_t addr, std::uint8_t *buf, int len)
{
    return writeArray(IICB, addr, buf, static_cast<std::uint8_t>(len));
}

int Bridge::i2cRead(std::uint8_t addr, std::uint8_t *buf, int len)
{
    return readArray(IICB, addr, buf, static_cast<std::uint8_t>(len));
}

std::uint16_t Bridge::readReg(std::uint8_t block, std::uint16_t addr, std::uint8_t len)
{
    std::uint8_t data[2] = {0, 0};
    const std::uint16_t index = static_cast<std::uint16_t>(block << 8);
    usb_.controlTransfer(kCtrlIn, 0, addr, index, data, len, kCtrlTimeoutMs);
    return static_cast<std::uint16_t>((data[1] << 8) | data[0]);
}

int Bridge::writeReg(std::uint8_t block, std::uint16_t addr, std::uint16_t val, std::uint8_t len)
{
    std::uint8_t data[2];
    const std::uint16_t index = static_cast<std::uint16_t>((block << 8) | 0x10);
    data[0] = len == 1 ? static_cast<std::uint8_t>(val & 0xff) : static_cast<std::uint8_t>(val >> 8);
    data[1] = static_cast<std::uint8_t>(val & 0xff);
    return usb_.controlTransfer(kCtrlOut, 0, addr, index, data, len, kCtrlTimeoutMs);
}

std::uint16_t Bridge::demodReadReg(std::uint8_t page, std::uint16_t addr, std::uint8_t len)
{
    std::uint8_t data[2] = {0, 0};
    const std::uint16_t a = static_cast<std::uint16_t>((addr << 8) | 0x20);
    usb_.controlTransfer(kCtrlIn, 0, a, page, data, len, kCtrlTimeoutMs);
    return static_cast<std::uint16_t>((data[1] << 8) | data[0]);
}

int Bridge::demodWriteReg(std::uint8_t page, std::uint16_t addr, std::uint16_t val, std::uint8_t len)
{
    std::uint8_t data[2];
    const std::uint16_t index = static_cast<std::uint16_t>(0x10 | page);
    const std::uint16_t a = static_cast<std::uint16_t>((addr << 8) | 0x20);
    data[0] = len == 1 ? static_cast<std::uint8_t>(val & 0xff) : static_cast<std::uint8_t>(val >> 8);
    data[1] = static_cast<std::uint8_t>(val & 0xff);
    const int r = usb_.controlTransfer(kCtrlOut, 0, a, index, data, len, kCtrlTimeoutMs);
    demodReadReg(0x0a, 0x01, 1);
    return r == len ? 0 : -1;
}

void Bridge::setGpioBit(std::uint8_t gpio, bool val)
{
    const std::uint16_t bit = static_cast<std::uint16_t>(1u << gpio);
    std::uint16_t r = readReg(SYSB, GPO, 1);
    r = val ? (r | bit) : (r & ~bit);
    writeReg(SYSB, GPO, r, 1);
}

void Bridge::setGpioOutput(std::uint8_t gpio)
{
    const std::uint16_t bit = static_cast<std::uint16_t>(1u << gpio);
    std::uint16_t r = readReg(SYSB, GPD, 1);
    writeReg(SYSB, GPD, static_cast<std::uint16_t>(r & ~bit), 1);
    r = readReg(SYSB, GPOE, 1);
    writeReg(SYSB, GPOE, static_cast<std::uint16_t>(r | bit), 1);
}

void Bridge::setI2cRepeater(bool on) { demodWriteReg(1, 0x01, on ? 0x18 : 0x10, 1); }

int Bridge::setFir()
{
    std::uint8_t fir[20];
    for (int i = 0; i < 8; ++i) {
        const int val = fir_[i];
        if (val < -128 || val > 127) return -1;
        fir[i] = static_cast<std::uint8_t>(val);
    }
    for (int i = 0; i < 8; i += 2) {
        const int val0 = fir_[8 + i];
        const int val1 = fir_[8 + i + 1];
        if (val0 < -2048 || val0 > 2047 || val1 < -2048 || val1 > 2047) return -1;
        fir[8 + i * 3 / 2] = static_cast<std::uint8_t>(val0 >> 4);
        fir[8 + i * 3 / 2 + 1] = static_cast<std::uint8_t>((val0 << 4) | ((val1 >> 8) & 0x0f));
        fir[8 + i * 3 / 2 + 2] = static_cast<std::uint8_t>(val1);
    }
    for (int i = 0; i < static_cast<int>(sizeof fir); ++i)
        if (demodWriteReg(1, static_cast<std::uint16_t>(0x1c + i), fir[i], 1)) return -1;
    return 0;
}

// ------------------------------------------------------------------ baseband

void Bridge::initBaseband()
{
    // USB
    writeReg(USBB, USB_SYSCTL, 0x09, 1);
    writeReg(USBB, USB_EPA_MAXPKT, 0x0002, 2);
    writeReg(USBB, USB_EPA_CTL, 0x1002, 2);

    // demodulator power
    writeReg(SYSB, DEMOD_CTL_1, 0x22, 1);
    writeReg(SYSB, DEMOD_CTL, 0xe8, 1);

    // demodulator soft reset (bit 3)
    demodWriteReg(1, 0x01, 0x14, 1);
    demodWriteReg(1, 0x01, 0x10, 1);

    // spectrum inversion and adjacent channel rejection off
    demodWriteReg(1, 0x15, 0x00, 1);
    demodWriteReg(1, 0x16, 0x0000, 2);

    // DDC shift and IF frequency registers cleared
    for (std::uint16_t i = 0; i < 6; ++i) demodWriteReg(1, static_cast<std::uint16_t>(0x16 + i), 0x00, 1);

    setFir();

    // SDR mode, DAGC off (bit 5)
    demodWriteReg(0, 0x19, 0x05, 1);

    // FSM state-holding register
    demodWriteReg(1, 0x93, 0xf0, 1);
    demodWriteReg(1, 0x94, 0x0f, 1);

    // AGC off (en_dagc, bit 0)
    demodWriteReg(1, 0x11, 0x00, 1);

    // RF and IF AGC loop off
    demodWriteReg(1, 0x04, 0x00, 1);

    // PID filter off (enable_PID = 0)
    demodWriteReg(0, 0x61, 0x60, 1);

    // opt_adc_iq = 0, default ADC_I / ADC_Q datapath
    demodWriteReg(0, 0x06, 0x80, 1);

    // Zero-IF mode (en_bbin), DC cancellation (en_dc_est), IQ estimation / compensation
    // (en_iq_comp, en_iq_est)
    demodWriteReg(1, 0xb1, 0x1b, 1);

    // 4.096 MHz clock output on pin TP_CK0 off
    demodWriteReg(0, 0x0d, 0x83, 1);
}

int Bridge::close()
{
    int r = 0;
    if (const TunerIface *t = tunerIface(tunerType_); t->exit) {
        setI2cRepeater(true);
        r = t->exit(this);
        setI2cRepeater(false);
    }
    // demodulator and ADCs off
    writeReg(SYSB, DEMOD_CTL, 0x20, 1);
    return r;
}

int Bridge::setIfFreq(std::uint32_t freq)
{
    std::uint32_t rtlXtal = 0;
    xtalFreq(&rtlXtal, nullptr);
    if (!rtlXtal) return -2;
    const std::int32_t ifFreq = static_cast<std::int32_t>(((freq * twoPow(22)) / rtlXtal) * -1);
    int r = demodWriteReg(1, 0x19, static_cast<std::uint16_t>((ifFreq >> 16) & 0x3f), 1);
    r |= demodWriteReg(1, 0x1a, static_cast<std::uint16_t>((ifFreq >> 8) & 0xff), 1);
    r |= demodWriteReg(1, 0x1b, static_cast<std::uint16_t>(ifFreq & 0xff), 1);
    return r;
}

int Bridge::setSampleFreqCorrection(double ppm)
{
    const std::int16_t offs = static_cast<std::int16_t>(ppm * -1 * twoPow(24) / 1000000);
    int r = demodWriteReg(1, 0x3f, static_cast<std::uint16_t>(offs & 0xff), 1);
    r |= demodWriteReg(1, 0x3e, static_cast<std::uint16_t>((offs >> 8) & 0x3f), 1);
    return r;
}

void Bridge::xtalFreq(std::uint32_t *rtlHz, std::uint32_t *tunerHz) const
{
    if (rtlHz) *rtlHz = static_cast<std::uint32_t>(rtlXtal_ * (1.0 + corr_ / 1e6));
    if (tunerHz) *tunerHz = static_cast<std::uint32_t>(tunXtal_ * (1.0 + corr_ / 1e6));
}

std::uint32_t Bridge::tunerClock() const
{
    std::uint32_t f = 0;
    xtalFreq(nullptr, &f);
    return f;
}

bool Bridge::checkDongleModel(const char *manufacturer, const char *product) const
{
    return std::strcmp(manufact_, manufacturer) == 0 && std::strcmp(product_, product) == 0;
}

bool Bridge::blogV4() const { return checkDongleModel("RTLSDRBlog", "Blog V4"); }
bool Bridge::blogV4L() const { return checkDongleModel("RTLSDRBlog", "Blog V4L"); }

// ------------------------------------------------------------------ tuner calls

int Bridge::tunerInit()
{
    const TunerIface *t = tunerIface(tunerType_);
    return t->init ? t->init(this) : 0;
}

int Bridge::tunerExit()
{
    const TunerIface *t = tunerIface(tunerType_);
    return t->exit ? t->exit(this) : 0;
}

int Bridge::tunerSetFreq(std::uint32_t hz)
{
    const TunerIface *t = tunerIface(tunerType_);
    return t->setFreq ? t->setFreq(this, hz) : -1;
}

int Bridge::tunerSetBw(int hz)
{
    const TunerIface *t = tunerIface(tunerType_);
    return t->setBw ? t->setBw(this, hz) : 0;
}

int Bridge::tunerSetGain(int tenthDb)
{
    const TunerIface *t = tunerIface(tunerType_);
    return t->setGain ? t->setGain(this, tenthDb) : 0;
}

int Bridge::tunerSetGainMode(bool manual)
{
    const TunerIface *t = tunerIface(tunerType_);
    return t->setGainMode ? t->setGainMode(this, manual ? 1 : 0) : 0;
}

// ------------------------------------------------------------------ open

int Bridge::open(const char *manufacturer, const char *product)
{
    std::strncpy(manufact_, manufacturer ? manufacturer : "", sizeof manufact_ - 1);
    std::strncpy(product_, product ? product : "", sizeof product_ - 1);
    rtlXtal_ = kDefRtlXtal;

    // a dummy write: a device that does not answer is not an RTL2832U in a usable state
    if (writeReg(USBB, USB_SYSCTL, 0x09, 1) < 0) return -1;

    initBaseband();

    // tuner probe
    setI2cRepeater(true);
    tunerType_ = Tuner::Unknown;
    if (i2cReadReg(E4K_I2C_ADDR, E4K_CHECK_ADDR) == E4K_CHECK_VAL) {
        tunerType_ = Tuner::E4000;
    } else if (i2cReadReg(FC0013_I2C_ADDR, FC0013_CHECK_ADDR) == FC0013_CHECK_VAL) {
        tunerType_ = Tuner::FC0013;
    } else if (i2cReadReg(R820T_I2C_ADDR, R82XX_CHECK_ADDR) == R82XX_CHECK_VAL) {
        tunerType_ = Tuner::R820T;
    } else if (i2cReadReg(R828D_I2C_ADDR, R82XX_CHECK_ADDR) == R82XX_CHECK_VAL) {
        tunerType_ = Tuner::R828D;
    } else {
        // GPIOs, and a tuner reset before probing
        setGpioOutput(4);
        setGpioBit(4, true);
        setGpioBit(4, false);
        if ((i2cReadReg(FC2580_I2C_ADDR, FC2580_CHECK_ADDR) & 0x7f) == FC2580_CHECK_VAL) {
            tunerType_ = Tuner::FC2580;
        } else if (i2cReadReg(FC0012_I2C_ADDR, FC0012_CHECK_ADDR) == FC0012_CHECK_VAL) {
            setGpioOutput(6);
            tunerType_ = Tuner::FC0012;
        }
    }

    // the RTL2832U clock drives the tuner by default
    tunXtal_ = rtlXtal_;

    switch (tunerType_) {
    case Tuner::R828D:
        // the R828D's own 16 MHz crystal, except on the Blog V4 (28.8 MHz)
        if (!blogV4()) tunXtal_ = R828D_XTAL_FREQ;
        [[fallthrough]];
    case Tuner::R820T:
        // Zero-IF mode off
        demodWriteReg(1, 0xb1, 0x1a, 1);
        // only the In-phase ADC input
        demodWriteReg(0, 0x08, 0x4d, 1);
        // the R82xx use a 3.57 MHz IF for the DVB-T 6 MHz mode, 4.57 MHz for the 8 MHz mode
        setIfFreq(R82XX_IF_FREQ);
        // spectrum inversion on
        demodWriteReg(1, 0x15, 0x01, 1);
        break;
    case Tuner::Unknown:
        setDirectSampling(1);
        break;
    default: break;
    }

    tunerInit();
    setI2cRepeater(false);
    return 0;
}

// ------------------------------------------------------------------ settings

int Bridge::setCenterFreq(std::uint32_t freq)
{
    int r = -1;
    if (directSampling_) {
        r = setIfFreq(freq);
    } else {
        setI2cRepeater(true);
        r = tunerSetFreq(freq - offsFreq_);
        setI2cRepeater(false);
        // r82xx_set_freq can return 0 with its PLL unlocked (a frequency beyond the tuner's range)
        if (r == 0 && (tunerType_ == Tuner::R820T || tunerType_ == Tuner::R828D) && !ts_->r82xx.has_lock) r = -1;
    }
    freq_ = r == 0 ? freq : 0;
    return r;
}

int Bridge::setFreqCorrection(double ppm)
{
    if (corr_ == ppm) return 0;
    corr_ = ppm;
    int r = setSampleFreqCorrection(ppm);
    // the corrected crystal into the E4000 and R82xx state
    xtalFreq(nullptr, &ts_->e4k.vco.fosc);
    xtalFreq(nullptr, &ts_->r82xxCfg.xtal);
    if (freq_) r |= setCenterFreq(freq_);
    return r;
}

int Bridge::tunerGains(int *gains) const
{
    // tenths of a dB
    static const int kE4k[] = {-10, 15, 40, 65, 90, 115, 140, 165, 190, 215, 240, 290, 340, 420};
    static const int kFc0012[] = {-99, -40, 71, 179, 192};
    static const int kFc0013[] = {-99, -73, -65, -63, -60, -58, -54, 58, 61, 63, 65, 67,
                                  68, 70, 71, 179, 181, 182, 184, 186, 188, 191, 197};
    static const int kR82xx[] = {0, 9, 14, 27, 37, 77, 87, 125, 144, 157, 166, 197, 207, 229, 254,
                                 280, 297, 328, 338, 364, 372, 386, 402, 421, 434, 439, 445, 480, 496};
    static const int kNone[] = {0};
    const int *p = kNone;
    int n = 1;
    switch (tunerType_) {
    case Tuner::E4000: p = kE4k; n = static_cast<int>(sizeof kE4k / sizeof kE4k[0]); break;
    case Tuner::FC0012: p = kFc0012; n = static_cast<int>(sizeof kFc0012 / sizeof kFc0012[0]); break;
    case Tuner::FC0013: p = kFc0013; n = static_cast<int>(sizeof kFc0013 / sizeof kFc0013[0]); break;
    case Tuner::R820T:
    case Tuner::R828D: p = kR82xx; n = static_cast<int>(sizeof kR82xx / sizeof kR82xx[0]); break;
    default: break;
    }
    if (gains) std::memcpy(gains, p, static_cast<std::size_t>(n) * sizeof(int));
    return n;
}

int Bridge::setTunerBandwidth(std::uint32_t bw)
{
    setI2cRepeater(true);
    const int r = tunerSetBw(static_cast<int>(bw > 0 ? bw : rate_));
    setI2cRepeater(false);
    if (r) return r;
    bw_ = bw;
    return 0;
}

int Bridge::setTunerGain(int gain)
{
    setI2cRepeater(true);
    const int r = tunerSetGain(gain);
    setI2cRepeater(false);
    gain_ = r == 0 ? gain : 0;
    return r;
}

int Bridge::setTunerGainMode(bool manual)
{
    setI2cRepeater(true);
    const int r = tunerSetGainMode(manual);
    setI2cRepeater(false);
    return r;
}

int Bridge::setSampleRate(std::uint32_t sampRate)
{
    if (!validSampleRate(sampRate)) return -EINVAL;

    std::uint32_t rsampRatio = static_cast<std::uint32_t>((rtlXtal_ * twoPow(22)) / sampRate);
    rsampRatio &= 0x0ffffffc;
    const std::uint32_t realRsampRatio = rsampRatio | ((rsampRatio & 0x08000000) << 1);
    exactRate_ = (rtlXtal_ * twoPow(22)) / realRsampRatio;
    rate_ = static_cast<std::uint32_t>(exactRate_);

    setI2cRepeater(true);
    tunerSetBw(static_cast<int>(bw_ > 0 ? bw_ : rate_));
    setI2cRepeater(false);

    int r = demodWriteReg(1, 0x9f, static_cast<std::uint16_t>(rsampRatio >> 16), 2);
    r |= demodWriteReg(1, 0xa1, static_cast<std::uint16_t>(rsampRatio & 0xffff), 2);
    r |= setSampleFreqCorrection(corr_);

    // demodulator soft reset (bit 3)
    r |= demodWriteReg(1, 0x01, 0x14, 1);
    r |= demodWriteReg(1, 0x01, 0x10, 1);

    // the offset of offset tuning follows the rate
    if (offsFreq_) setOffsetTuning(true);
    return r;
}

int Bridge::setAgcMode(bool on) { return demodWriteReg(0, 0x19, on ? 0x25 : 0x05, 1); }

int Bridge::setDirectSampling(int on)
{
    int r = 0;
    if (on) {
        setI2cRepeater(true);
        r = tunerExit();
        setI2cRepeater(false);
        // Zero-IF mode off
        r |= demodWriteReg(1, 0xb1, 0x1a, 1);
        // spectrum inversion off
        r |= demodWriteReg(1, 0x15, 0x00, 1);
        // only the In-phase ADC input
        r |= demodWriteReg(0, 0x08, 0x4d, 1);
        // I and Q ADC swapped: selects between the two inputs
        r |= demodWriteReg(0, 0x06, on > 1 ? 0x90 : 0x80, 1);
        directSampling_ = on;
    } else {
        setI2cRepeater(true);
        r |= tunerInit();
        setI2cRepeater(false);
        if (tunerType_ == Tuner::R820T || tunerType_ == Tuner::R828D) {
            r |= setIfFreq(R82XX_IF_FREQ);
            // spectrum inversion on
            r |= demodWriteReg(1, 0x15, 0x01, 1);
        } else {
            r |= setIfFreq(0);
            // In-phase and Quadrature ADC inputs
            r |= demodWriteReg(0, 0x08, 0xcd, 1);
            // Zero-IF mode on
            r |= demodWriteReg(1, 0xb1, 0x1b, 1);
        }
        // opt_adc_iq = 0, default ADC_I / ADC_Q datapath
        r |= demodWriteReg(0, 0x06, 0x80, 1);
        directSampling_ = 0;
    }
    r |= setCenterFreq(freq_);
    return r;
}

int Bridge::setOffsetTuning(bool on)
{
    if (tunerType_ == Tuner::R820T || tunerType_ == Tuner::R828D) return -2;
    if (directSampling_) return -3;
    // keenerd's 1/f noise measurements
    offsFreq_ = on ? (rate_ / 2) * 170 / 100 : 0;
    int r = setIfFreq(offsFreq_);
    setI2cRepeater(true);
    const int bw = on ? static_cast<int>(2 * offsFreq_) : static_cast<int>(bw_ > 0 ? bw_ : rate_);
    tunerSetBw(bw);
    setI2cRepeater(false);
    if (freq_ > offsFreq_) r |= setCenterFreq(freq_);
    return r;
}

int Bridge::resetBuffer()
{
    writeReg(USBB, USB_EPA_CTL, 0x1002, 2);
    writeReg(USBB, USB_EPA_CTL, 0x0000, 2);
    return 0;
}

int Bridge::setBiasTeeGpio(int gpio, bool on)
{
    setGpioOutput(static_cast<std::uint8_t>(gpio));
    setGpioBit(static_cast<std::uint8_t>(gpio), on);
    return 0;
}

} // namespace rtlsdr
} // namespace device
} // namespace sdrplay

// ------------------------------------------------------------------ tuner driver bridge (rtlsdr_i2c.h)

using sdrplay::device::rtlsdr::Bridge;

extern "C" int rtlsdr_check_dongle_model(void *dev, char *manufact_check, char *product_check)
{
    return dev && static_cast<Bridge *>(dev)->checkDongleModel(manufact_check, product_check) ? 1 : 0;
}

extern "C" int rtlsdr_set_bias_tee_gpio(void *dev, int gpio, int on)
{
    if (!dev) return -1;
    return static_cast<Bridge *>(dev)->setBiasTeeGpio(gpio, on != 0);
}

extern "C" uint32_t rtlsdr_get_tuner_clock(void *dev)
{
    return dev ? static_cast<Bridge *>(dev)->tunerClock() : 0;
}

extern "C" int rtlsdr_i2c_write_fn(void *dev, uint8_t addr, uint8_t *buf, int len)
{
    return dev ? static_cast<Bridge *>(dev)->i2cWrite(addr, buf, len) : -1;
}

extern "C" int rtlsdr_i2c_read_fn(void *dev, uint8_t addr, uint8_t *buf, int len)
{
    return dev ? static_cast<Bridge *>(dev)->i2cRead(addr, buf, len) : -1;
}
