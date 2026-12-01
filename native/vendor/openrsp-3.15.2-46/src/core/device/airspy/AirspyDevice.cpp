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

#include "core/device/airspy/AirspyDevice.h"

#include "core/device/DefaultParams.h"
#include "core/log/Logger.h"
#include "platform/Clock.h"
#include "platform/Thread.h"
#include "platform/Usb.h"

#include <algorithm>
#include <cctype>
#include <cmath>
#include <cstdarg>
#include <cstdio>
#include <cstring>
#include <string>

extern "C" {
#include "iqconverter_int16.h"
}
#include "filters.h"

namespace sdrplay {
namespace device {

namespace {

using airspy::Board;
using airspy::GainMode;

// The selected Airspy whose info() the embedding client reads, and the gain mode.
std::mutex gInfoM;
const AirspyDevice *gCurrent = nullptr;
std::atomic<int> gGainMode{static_cast<int>(GainMode::Linearity)};

constexpr std::uint32_t kSlotWaitMs = 100;
constexpr int kNumGains = airspy::kGainCount;
constexpr double kTunerMinHz = 24e6;
constexpr double kTunerMaxHz = 1800e6;
// Packing (12-bit transfers, 3/4 of the bytes) above this device rate: the R2's 10 MS/s.
constexpr std::uint32_t kPackingAboveHz = 6000000;
// Raw bytes converted at a time: 16384 real samples, 8192 I/Q pairs.
constexpr std::size_t kChunkUnpacked = 32768;
constexpr std::size_t kChunkPacked = 24576;

iqconverter_int16_t *cnv(void *p) { return static_cast<iqconverter_int16_t *>(p); }

const char *boardName(Board b)
{
    switch (b) {
    case Board::R2: return "Airspy R2";
    case Board::Mini: return "Airspy Mini";
    default: return "Airspy";
    }
}

// The board from the firmware's version string ("AirSpy NOS ..." on the R2, "AirSpy MINI ..." on
// the Mini).
Board boardFromVersion(const char *v)
{
    std::string s(v);
    for (auto &c : s) c = static_cast<char>(std::toupper(static_cast<unsigned char>(c)));
    if (s.find("MINI") != std::string::npos) return Board::Mini;
    if (s.find("NOS") != std::string::npos) return Board::R2;
    return Board::Unknown;
}

// Output block length for a stream rate (samples, before decimation; multiples of 32).
std::size_t blockSamples(double fsHz) { return fsHz >= 5e6 ? 16128 : fsHz >= 900000 ? 8064 : 2016; }

std::int16_t twice(std::int16_t v)
{
    const int x = 2 * static_cast<int>(v);
    return static_cast<std::int16_t>(x > 32767 ? 32767 : x < -32768 ? -32768 : x);
}

} // namespace

struct AirspyDevice::Xfer {
    AirspyDevice *dev = nullptr;
    std::unique_ptr<platform::UsbTransfer> t;
    std::uint8_t *mem = nullptr; // UsbDevice stream memory, or own
    std::vector<std::uint8_t> own;
    int len = 0;
};

namespace airspy {

Info info()
{
    std::lock_guard<std::mutex> l(gInfoM);
    return gCurrent ? gCurrent->snapshot() : Info{};
}

void setGainMode(GainMode mode) { gGainMode.store(static_cast<int>(mode)); }

GainMode gainMode() { return static_cast<GainMode>(gGainMode.load()); }

} // namespace airspy

AirspyDevice::AirspyDevice(const DeviceContext &ctx) : ctx_(ctx), ring_(kRingBytes)
{
    conv_ = iqconverter_int16_create(HB_KERNEL_INT16, HB_KERNEL_INT16_LEN);
    if (!ctx_.usb) return;
    proto_.reset(new airspy::Protocol(*ctx_.usb));
    // no other thread sees the device before gCurrent is set
    if (proto_->open() != airspy::kSuccess) {
        logf(log::Level::Error, __func__, "Airspy not answering");
        return;
    }
    opened_ = true;
    board_ = boardFromVersion(proto_->version());
    const airspy::PartIdSerial &ps = proto_->partIdSerial();
    std::snprintf(serial_, sizeof serial_, "%08X%08X", ps.serialNo[2], ps.serialNo[3]);
    numRates_ = std::min(proto_->numRates(), 8);
    std::copy(proto_->rates(), proto_->rates() + numRates_, rates_);
    std::sort(rates_, rates_ + numRates_, [](std::uint32_t a, std::uint32_t b) { return a > b; });
    logf(log::Level::Message, __func__, "%s \"%s\", serial %s, %d rates (highest %u), packing %s", boardName(board_),
         proto_->version(), serial_, numRates_, numRates_ ? rates_[0] : 0u,
         proto_->packingSupported() ? "supported" : "not supported");
    std::lock_guard<std::mutex> g(gInfoM);
    gCurrent = this;
}

AirspyDevice::~AirspyDevice()
{
    {
        std::lock_guard<std::mutex> g(gInfoM);
        if (gCurrent == this) gCurrent = nullptr;
    }
    releaseHardware();
    if (conv_) iqconverter_int16_free(cnv(conv_));
}

const ModelInfo &AirspyDevice::model() const { return *modelByHwVer(kHwAirspy); }

void AirspyDevice::writeDefaults(ipc::CmdMap &map) { writeDefaultParams(map, 0, 0.0, false); }

const sdrplay_api_RxChannelParamsT &AirspyDevice::rx() const { return ctx_.params->rxChannelA; }

void AirspyDevice::logf(log::Level l, const char *fn, const char *fmt, ...) const
{
    if (!ctx_.log) return;
    char buf[512];
    va_list ap;
    va_start(ap, fmt);
    std::vsnprintf(buf, sizeof buf, fmt, ap);
    va_end(ap);
    ctx_.log->log(l, fn, "%s", buf);
}

airspy::Info AirspyDevice::snapshot() const
{
    // never waits for the device: while a command holds it (its USB transfers may need the thread
    // asking, as under WebUSB), the last snapshot is returned
    std::unique_lock<std::mutex> l(m_, std::try_to_lock);
    std::lock_guard<std::mutex> c(lastM_);
    if (l.owns_lock()) last_ = snapshotLocked();
    return last_;
}

airspy::Info AirspyDevice::snapshotLocked() const
{
    airspy::Info i;
    if (!opened_) return i;
    i.open = true;
    i.board = board_;
    i.boardName = boardName(board_);
    std::snprintf(i.version, sizeof i.version, "%.63s", proto_->version());
    std::snprintf(i.serial, sizeof i.serial, "%s", serial_);
    i.numRates = numRates_;
    std::copy(rates_, rates_ + numRates_, i.rates);
    i.maxFsHz = numRates_ ? rates_[0] : 0;
    i.numGains = kNumGains;
    i.gainMode = streaming_ ? appliedMode_ : airspy::gainMode();
    i.tunerMinHz = kTunerMinHz;
    i.tunerMaxHz = kTunerMaxHz;
    i.agc = agc_;
    i.gainStep = gainStep_;
    i.fsHz = streaming_ ? fsHz_ : 0;
    i.deviceFsHz = streaming_ ? deviceRate_ : 0;
    i.packing = proto_->packing();
    return i;
}

std::uint32_t AirspyDevice::deviceRateFor(double fsHz) const
{
    std::uint32_t best = 0;
    for (int k = 0; k < numRates_; ++k)
        if (rates_[k] >= fsHz && (best == 0 || rates_[k] < best)) best = rates_[k];
    return best;
}

// ------------------------------------------------------------------ parameters (under m_)

sdrplay_api_ErrT AirspyDevice::checkRf(double rfHz) const
{
    if (!(rfHz >= kTunerMinHz && rfHz <= kTunerMaxHz)) {
        logf(log::Level::Error, __func__, "frequency %.0f Hz outside %.0f - %.0f Hz", rfHz, kTunerMinHz, kTunerMaxHz);
        return sdrplay_api_OutOfRange;
    }
    return sdrplay_api_Success;
}

sdrplay_api_ErrT AirspyDevice::applyRf()
{
    const double rf = rx().tunerParams.rfFreq.rfHz;
    const sdrplay_api_ErrT e = checkRf(rf);
    if (e != sdrplay_api_Success) return e;
    // a signal shown too high (a fast crystal) needs a positive ppm
    const double tuned = rf * (1.0 + ctx_.params->devParams.ppm * 1e-6);
    if (proto_->setFreq(static_cast<std::uint32_t>(std::llround(tuned))) != airspy::kSuccess) {
        logf(log::Level::Error, __func__, "cannot tune to %.0f Hz", tuned);
        return sdrplay_api_RfUpdateError;
    }
    rfHz_ = rf;
    return sdrplay_api_Success;
}

void AirspyDevice::applyGain(bool post)
{
    const auto &g = rx().tunerParams.gain;
    const bool agc = rx().ctrlParams.agc.enable != sdrplay_api_AGC_DISABLE;
    const GainMode mode = airspy::gainMode();
    const int step = std::clamp(static_cast<int>(g.LNAstate), 0, kNumGains - 1);
    const int value = kNumGains - 1 - step; // libairspy's gain value, 21 = the highest gain
    const bool lin = mode == GainMode::Linearity;
    if (agc) {
        // the step's own VGA gain under the LNA and mixer AGC
        const int idx = airspy::gainTableIndex(value);
        proto_->setLnaAgc(1);
        proto_->setMixerAgc(1);
        proto_->setVgaGain(lin ? airspy::kLinearityVga[idx] : airspy::kSensitivityVga[idx]);
    } else if (lin) {
        proto_->setLinearityGain(static_cast<std::uint8_t>(value));
    } else {
        proto_->setSensitivityGain(static_cast<std::uint8_t>(value));
    }
    const int curr = agc ? 0 : value;
    const bool changed = curr != gainValue_ || agc != agc_;
    gainValue_ = curr;
    gainStep_ = step;
    agc_ = agc;
    appliedMode_ = mode;
    auto &gv = ctx_.params->rxChannelA.tunerParams.gain.gainVals;
    gv.curr = static_cast<float>(curr);
    gv.min = 0.f;
    gv.max = static_cast<float>(kNumGains - 1);
    if (post && changed && ctx_.events) {
        sdrplay_api_EventParamsT p{};
        p.gainParams.gRdB = static_cast<unsigned>(g.gRdB);
        p.gainParams.lnaGRdB = 0;
        p.gainParams.currGain = curr;
        ctx_.events->postEvent(sdrplay_api_GainChange, sdrplay_api_Tuner_A, p);
    }
}

void AirspyDevice::applyBiasT()
{
    proto_->setRfBias(ctx_.params->rxChannelA.rsp1aTunerParams.biasTEnable == 1 ? 1 : 0);
}

void AirspyDevice::stageDecimation()
{
    const auto &d = rx().ctrlParams.decimation;
    std::lock_guard<std::mutex> l(dspM_);
    stagedDec_ = dsp::updateDecimation(d.enable != 0, d.decimationFactor, d.wideBandSignal);
    decStaged_ = true;
}

void AirspyDevice::stagePipe(bool restart)
{
    std::lock_guard<std::mutex> r(ringM_);
    rHead_ = rFill_ = 0;
    ++gen_;
    stagedPipe_.deviceRate = deviceRate_;
    stagedPipe_.fsHz = fsHz_;
    stagedPipe_.packing = proto_->packing();
    stagedPipe_.restart = restart;
    xferGroup_ = proto_->packing() ? 12 : 8;
}

// ------------------------------------------------------------------ commands

sdrplay_api_ErrT AirspyDevice::init()
{
    std::lock_guard<std::mutex> l(m_);
    if (!opened_ || !ctx_.params) return sdrplay_api_HwError;
    if (streaming_) return sdrplay_api_AlreadyInitialised;
    const double fs = ctx_.params->devParams.fsFreq.fsHz;
    const std::uint32_t rate = fs >= kMinFsHz ? deviceRateFor(fs) : 0;
    if (!rate) {
        logf(log::Level::Error, __func__, "sample rate %.0f Hz not supported (%.0f - %u)", fs, kMinFsHz,
             numRates_ ? rates_[0] : 0u);
        return sdrplay_api_OutOfRange;
    }
    sdrplay_api_ErrT e = checkRf(rx().tunerParams.rfFreq.rfHz);
    if (e != sdrplay_api_Success) return e;
    if (proto_->setSampleRate(rate) != airspy::kSuccess) return sdrplay_api_FsUpdateError;
    deviceRate_ = rate;
    fsHz_ = fs;
    if (proto_->packingSupported()) proto_->setPacking(rate > kPackingAboveHz ? 1 : 0);
    applyBiasT();
    applyGain(false);
    stageDecimation();
    {
        std::lock_guard<std::mutex> d(dspM_);
        grChanged_ = rfChanged_ = fsChanged_ = 0;
    }
    stagePipe(true);
    if (ctx_.sink) ctx_.sink->restart();
    if (ctx_.usb) {
        if (proto_->startRx() != airspy::kSuccess) {
            logf(log::Level::Error, __func__, "receiver mode not accepted");
            return sdrplay_api_HwError;
        }
        e = startTransfers();
        if (e != sdrplay_api_Success) {
            proto_->stopRx();
            return e;
        }
    }
    streaming_ = true;
    e = applyRf();
    if (e != sdrplay_api_Success) {
        streaming_ = false;
        proto_->stopRx();
        stopTransfers();
        return e;
    }
    logf(log::Level::Message, __func__, "fs %.0f Hz (device %u Hz%s), rf %.0f Hz, gain %s %d", fsHz_, deviceRate_,
         proto_->packing() ? ", packed" : "", rfHz_, agc_ ? "AGC, step" : "step", gainStep_);
    return sdrplay_api_Success;
}

sdrplay_api_ErrT AirspyDevice::uninit()
{
    std::lock_guard<std::mutex> l(m_);
    if (!streaming_) return sdrplay_api_NotInitialised;
    streaming_ = false;
    proto_->stopRx();
    stopTransfers();
    {
        std::lock_guard<std::mutex> r(ringM_);
        rHead_ = rFill_ = 0;
        ++gen_;
    }
    ringCv_.notify_all();
    return sdrplay_api_Success;
}

sdrplay_api_ErrT AirspyDevice::update(sdrplay_api_TunerSelectT tuner, sdrplay_api_ReasonForUpdateT reason,
                                      sdrplay_api_ReasonForUpdateExtension1T ext1)
{
    (void)tuner;
    (void)ext1;
    std::lock_guard<std::mutex> l(m_);
    if (!streaming_) return sdrplay_api_NotInitialised;
    const std::uint32_t r = static_cast<std::uint32_t>(reason);
    sdrplay_api_ErrT e = sdrplay_api_Success;
    bool gr = false, rf = false, fs = false;
    if (r & sdrplay_api_Update_Dev_Fs) {
        const double want = ctx_.params->devParams.fsFreq.fsHz;
        const std::uint32_t rate = want >= kMinFsHz ? deviceRateFor(want) : 0;
        if (!rate) {
            logf(log::Level::Error, __func__, "sample rate %.0f Hz not supported", want);
            return sdrplay_api_OutOfRange;
        }
        const bool packing = proto_->packingSupported() && rate > kPackingAboveHz;
        if (rate != deviceRate_ || packing != proto_->packing()) {
            // a new device rate or format: the receiver restarts
            proto_->stopRx();
            stopTransfers();
            if (proto_->setSampleRate(rate) != airspy::kSuccess) return sdrplay_api_FsUpdateError;
            deviceRate_ = rate;
            if (proto_->packingSupported()) proto_->setPacking(packing ? 1 : 0);
            fsHz_ = want;
            stagePipe(false);
            if (proto_->startRx() != airspy::kSuccess) {
                streaming_ = false;
                return sdrplay_api_HwError;
            }
            e = startTransfers();
            if (e != sdrplay_api_Success) {
                streaming_ = false;
                proto_->stopRx();
                return e;
            }
            rf = true;
            e = applyRf();
            if (e != sdrplay_api_Success) return e;
        } else {
            fsHz_ = want;
            stagePipe(false);
        }
        fs = true;
    }
    if (r & (sdrplay_api_Update_Tuner_Gr | sdrplay_api_Update_Ctrl_Agc) || airspy::gainMode() != appliedMode_) {
        applyGain(true);
        gr = true;
    }
    if (r & (sdrplay_api_Update_Tuner_Frf | sdrplay_api_Update_Dev_Ppm)) {
        e = applyRf();
        if (e != sdrplay_api_Success) return e;
        rf = true;
    }
    if (r & sdrplay_api_Update_Rsp1a_BiasTControl) applyBiasT();
    if (r & sdrplay_api_Update_Ctrl_Decimation) stageDecimation();
    std::lock_guard<std::mutex> d(dspM_);
    grChanged_ |= gr;
    rfChanged_ |= rf;
    fsChanged_ |= fs;
    return sdrplay_api_Success;
}

sdrplay_api_ErrT AirspyDevice::internalUpdate(sdrplay_api_ReasonForInternalUpdateT reason)
{
    (void)reason;
    return sdrplay_api_Success;
}

void AirspyDevice::releaseHardware()
{
    std::lock_guard<std::mutex> l(m_);
    if (streaming_) {
        streaming_ = false;
        proto_->stopRx();
        stopTransfers();
    }
    ringCv_.notify_all();
    if (opened_) {
        proto_->setRfBias(0);
        opened_ = false;
    }
}

// ------------------------------------------------------------------ transfers

void AirspyDevice::transferDone(platform::UsbTransfer &t)
{
    Xfer *x = static_cast<Xfer *>(t.user);
    AirspyDevice *d = x->dev;
    if (t.status == platform::kXferCompleted && t.actualLength > 0) {
        // whole sample groups only, so the I / Q phase and the packing stay aligned
        const int group = d->xferGroup_.load();
        const int n = t.actualLength / group * group;
        if (n > 0) d->deliver(x->mem, static_cast<std::size_t>(n));
    }
    if (t.status == platform::kXferNoDevice) d->gone_ = true;
    if (d->xferActive_ && !d->gone_ && t.status != platform::kXferCancelled) {
        if (d->ctx_.usb->submitTransfer(t) == 0) return;
        d->gone_ = true;
    }
    --d->inFlight_;
}

sdrplay_api_ErrT AirspyDevice::startTransfers()
{
    const int len = proto_->transferBytes();
    xfers_.clear();
    gone_ = false;
    xferActive_ = true;
    for (int i = 0; i < airspy::kTransferCount; ++i) {
        std::unique_ptr<Xfer> x(new Xfer);
        x->dev = this;
        x->t = ctx_.usb->allocTransfer(0);
        if (!x->t) break;
        x->len = len;
        x->mem = ctx_.usb->allocStreamMemory(static_cast<std::size_t>(len));
        if (!x->mem) {
            x->own.resize(static_cast<std::size_t>(len));
            x->mem = x->own.data();
        }
        platform::UsbTransfer &t = *x->t;
        t.type = platform::UsbTransferType::Bulk;
        t.endpoint = airspy::kStreamEndpoint;
        t.timeoutMs = 0;
        t.buffer = x->mem;
        t.length = len;
        t.callback = &AirspyDevice::transferDone;
        t.user = x.get();
        xfers_.push_back(std::move(x));
    }
    int submitted = 0;
    for (auto &x : xfers_) {
        ++inFlight_;
        if (ctx_.usb->submitTransfer(*x->t) != 0) {
            --inFlight_;
            break;
        }
        ++submitted;
    }
    if (submitted == 0) {
        xferActive_ = false;
        logf(log::Level::Error, __func__, "bulk transfers could not be submitted");
        xfers_.clear();
        return sdrplay_api_HwError;
    }
    return sdrplay_api_Success;
}

void AirspyDevice::stopTransfers()
{
    xferActive_ = false;
    for (auto &x : xfers_)
        if (x->t) ctx_.usb->cancelTransfer(*x->t);
    // the completions run on the USB event thread
    const std::uint64_t t0 = platform::monotonicNanos();
    while (inFlight_.load() > 0 && platform::monotonicNanos() - t0 < 3000000000ull) platform::sleepMs(1);
    if (inFlight_.load() > 0) {
        logf(log::Level::Error, __func__, "%d transfers still in flight", inFlight_.load());
        // still owned by libusb: kept until the device object goes
        for (auto &x : xfers_) x.release();
    } else {
        for (auto &x : xfers_)
            if (x->own.empty() && x->mem) ctx_.usb->freeStreamMemory(x->mem, static_cast<std::size_t>(x->len));
    }
    xfers_.clear();
}

void AirspyDevice::deliver(const std::uint8_t *data, std::size_t len)
{
    std::lock_guard<std::mutex> l(ringM_);
    const std::size_t cap = ring_.size();
    if (len > cap - rFill_) {
        ringDropped_ += len;
        return;
    }
    std::size_t w = (rHead_ + rFill_) % cap;
    for (std::size_t done = 0; done < len;) {
        const std::size_t n = std::min(len - done, cap - w);
        std::memcpy(ring_.data() + w, data + done, n);
        done += n;
        w = (w + n) % cap;
    }
    rFill_ += len;
    ringCv_.notify_one();
}

// ------------------------------------------------------------------ stream thread

void AirspyDevice::runStream(const std::atomic<bool> &kill)
{
    while (!kill)
        if (!streamOnce(10)) platform::sleepMs(1);
}

void AirspyDevice::resetPipe(const Pipe &p)
{
    pipe_ = p;
    iqconverter_int16_reset(cnv(conv_));
    // the whole delay line (len / 2 samples, len bytes)
    std::memset(cnv(conv_)->delay_line, 0, static_cast<std::size_t>(cnv(conv_)->len));
    stages_.clear();
    // halving stages while the ratio is 2 or more, then the remaining ratio (1 - 2)
    double r = p.deviceRate;
    while (p.fsHz > 0 && r / p.fsHz >= 2.0) {
        stages_.emplace_back();
        stages_.back().configure(r, r / 2);
        r /= 2;
    }
    if (p.fsHz > 0 && r != p.fsHz) {
        stages_.emplace_back();
        stages_.back().configure(r, p.fsHz);
    }
    fifoI_.clear();
    fifoQ_.clear();
    fifoHead_ = 0;
    if (p.restart) {
        dec_.init();
        sampleNum_ = 0;
        resetFlag_ = true;
    }
}

void AirspyDevice::convert(const std::uint8_t *raw, std::size_t bytes)
{
    std::size_t n;
    if (pipe_.packing) {
        // 3 little-endian words carry 8 samples of 12 bits, most significant first
        const std::size_t words = bytes / 12 * 3;
        n = words / 3 * 8;
        unpacked_.resize(n);
        for (std::size_t i = 0, j = 0; i < words; i += 3, j += 8) {
            std::uint32_t w[3];
            for (int k = 0; k < 3; ++k) {
                const std::uint8_t *p = raw + 4 * (i + static_cast<std::size_t>(k));
                w[k] = static_cast<std::uint32_t>(p[0]) | static_cast<std::uint32_t>(p[1]) << 8 |
                       static_cast<std::uint32_t>(p[2]) << 16 | static_cast<std::uint32_t>(p[3]) << 24;
            }
            unpacked_[j + 0] = static_cast<std::uint16_t>((w[0] >> 20) & 0xfff);
            unpacked_[j + 1] = static_cast<std::uint16_t>((w[0] >> 8) & 0xfff);
            unpacked_[j + 2] = static_cast<std::uint16_t>(((w[0] & 0xff) << 4) | ((w[1] >> 28) & 0xf));
            unpacked_[j + 3] = static_cast<std::uint16_t>((w[1] & 0xfff0000) >> 16);
            unpacked_[j + 4] = static_cast<std::uint16_t>((w[1] & 0xfff0) >> 4);
            unpacked_[j + 5] = static_cast<std::uint16_t>(((w[1] & 0xf) << 8) | ((w[2] & 0xff000000) >> 24));
            unpacked_[j + 6] = static_cast<std::uint16_t>((w[2] >> 12) & 0xfff);
            unpacked_[j + 7] = static_cast<std::uint16_t>(w[2] & 0xfff);
        }
    } else {
        n = bytes / 8 * 4;
        unpacked_.resize(n);
        for (std::size_t i = 0; i < n; ++i)
            unpacked_[i] = static_cast<std::uint16_t>(raw[2 * i] | raw[2 * i + 1] << 8);
    }
    if (n == 0) return;
    // 12 bits offset binary to int16 (<< 4), then libairspy's real-to-I/Q converter: DC removal,
    // fs / 4 translation and the half-band filter; n real samples give n / 2 I/Q pairs
    real_.resize(n);
    for (std::size_t i = 0; i < n; ++i)
        real_[i] = static_cast<std::int16_t>((static_cast<int>(unpacked_[i]) - 2048) * 16);
    iqconverter_int16_process(cnv(conv_), real_.data(), static_cast<int>(n));
    const std::size_t m = n / 2;
    ci_.resize(m);
    cq_.resize(m);
    for (std::size_t k = 0; k < m; ++k) {
        ci_[k] = twice(real_[2 * k]);
        cq_[k] = twice(real_[2 * k + 1]);
    }
    for (auto &s : stages_) {
        ti_.clear();
        tq_.clear();
        s.process(ci_.data(), cq_.data(), ci_.size(), ti_, tq_);
        ci_.swap(ti_);
        cq_.swap(tq_);
    }
    if (fifoHead_ > 0 && fifoHead_ >= fifoI_.size() / 2) {
        fifoI_.erase(fifoI_.begin(), fifoI_.begin() + static_cast<std::ptrdiff_t>(fifoHead_));
        fifoQ_.erase(fifoQ_.begin(), fifoQ_.begin() + static_cast<std::ptrdiff_t>(fifoHead_));
        fifoHead_ = 0;
    }
    fifoI_.insert(fifoI_.end(), ci_.begin(), ci_.end());
    fifoQ_.insert(fifoQ_.end(), cq_.begin(), cq_.end());
}

bool AirspyDevice::streamOnce(std::uint32_t waitMs)
{
    {
        std::lock_guard<std::mutex> l(m_);
        if (!streaming_) return false;
    }
    std::uint32_t gen = 0;
    {
        std::lock_guard<std::mutex> r(ringM_);
        gen = gen_;
        if (gen != pipeGen_) {
            resetPipe(stagedPipe_);
            pipeGen_ = gen;
        }
    }
    // fill the FIFO with one block
    for (;;) {
        const std::size_t want = blockSamples(pipe_.fsHz);
        if (fifoI_.size() - fifoHead_ >= want) break;
        std::size_t take = 0;
        {
            std::unique_lock<std::mutex> l(ringM_);
            const std::size_t group = pipe_.packing ? 12 : 8;
            const std::size_t chunk = pipe_.packing ? kChunkPacked : kChunkUnpacked;
            ringCv_.wait_for(l, std::chrono::milliseconds(waitMs), [&] { return rFill_ >= chunk || gen_ != gen; });
            if (gen_ != gen) return false;
            take = std::min(rFill_, chunk) / group * group;
            if (take == 0) return false;
            raw_.resize(take);
            const std::size_t cap = ring_.size();
            for (std::size_t done = 0; done < take;) {
                const std::size_t k = std::min(take - done, cap - rHead_);
                std::memcpy(raw_.data() + done, ring_.data() + rHead_, k);
                done += k;
                rHead_ = (rHead_ + k) % cap;
            }
            rFill_ -= take;
        }
        convert(raw_.data(), take);
    }
    const std::size_t n = blockSamples(pipe_.fsHz);

    StreamBlock blk;
    const bool pub = ctx_.sink && ctx_.sink->acquire(blk, kSlotWaitMs);
    if (!pub) {
        scratchI_.resize(n);
        scratchQ_.resize(n);
        blk.xi = scratchI_.data();
        blk.xq = scratchQ_.data();
        blk.xiReadable = n;
        blk.xqReadable = n;
    }
    std::copy(fifoI_.begin() + static_cast<std::ptrdiff_t>(fifoHead_),
              fifoI_.begin() + static_cast<std::ptrdiff_t>(fifoHead_ + n), blk.xi);
    std::copy(fifoQ_.begin() + static_cast<std::ptrdiff_t>(fifoHead_),
              fifoQ_.begin() + static_cast<std::ptrdiff_t>(fifoHead_ + n), blk.xq);
    fifoHead_ += n;

    sdrplay_api_StreamCbParamsT cb{};
    const std::uint32_t reset = resetFlag_ ? 1 : 0;
    {
        std::lock_guard<std::mutex> d(dspM_);
        if (decStaged_) {
            dec_.setActive(stagedDec_);
            decStaged_ = false;
        }
        std::uint32_t out = static_cast<std::uint32_t>(n);
        if (dec_.enabled()) {
            const dsp::BlockBuffers b{blk.xi, blk.xq, blk.xiReadable, blk.xqReadable};
            dec_.run(b, out, reset != 0, false);
            out >>= dec_.active().shift;
        }
        cb.firstSampleNum = sampleNum_;
        cb.numSamples = out;
        cb.grChanged = grChanged_;
        cb.rfChanged = rfChanged_;
        cb.fsChanged = fsChanged_;
        sampleNum_ += out;
        if (pub) grChanged_ = rfChanged_ = fsChanged_ = 0;
    }
    if (pub) {
        bool current;
        {
            std::lock_guard<std::mutex> r(ringM_);
            current = gen == gen_;
        }
        if (current) {
            ctx_.sink->publish(blk, cb, reset);
            resetFlag_ = false;
        } else {
            ctx_.sink->cancel(blk);
        }
    }
    return true;
}

} // namespace device
} // namespace sdrplay
