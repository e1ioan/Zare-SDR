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

#include "core/device/rtlsdr/RtlSdrDevice.h"

#include "core/device/DefaultParams.h"
#include "core/log/Logger.h"
#include "platform/Clock.h"
#include "platform/Thread.h"
#include "platform/Usb.h"

#include <algorithm>
#include <cmath>
#include <cstdarg>
#include <cstdio>
#include <cstring>

namespace sdrplay {
namespace device {

namespace {

using rtlsdr::Tuner;

// The selected RTL-SDR whose info() the embedding client reads, and the direct sampling setting.
std::mutex gInfoM;
const RtlSdrDevice *gCurrent = nullptr;
std::atomic<int> gDirectSampling{static_cast<int>(rtlsdr::DirectSampling::Auto)};

constexpr std::uint8_t kStreamEndpoint = 0x81;
constexpr std::uint32_t kSlotWaitMs = 100;

const char *tunerName(Tuner t)
{
    switch (t) {
    case Tuner::E4000: return "Elonics E4000";
    case Tuner::FC0012: return "Fitipower FC0012";
    case Tuner::FC0013: return "Fitipower FC0013";
    case Tuner::FC2580: return "FCI FC2580";
    case Tuner::R820T: return "Rafael Micro R820T";
    case Tuner::R828D: return "Rafael Micro R828D";
    default: return "unknown tuner";
    }
}

// The tuner's own frequency range.
void tunerRange(Tuner t, double *lo, double *hi)
{
    switch (t) {
    case Tuner::E4000: *lo = 52e6; *hi = 2200e6; return;
    case Tuner::FC0012: *lo = 22e6; *hi = 948.6e6; return;
    case Tuner::FC0013: *lo = 22e6; *hi = 1100e6; return;
    case Tuner::FC2580: *lo = 146e6; *hi = 924e6; return;
    case Tuner::R820T:
    case Tuner::R828D: *lo = 24e6; *hi = 1766e6; return;
    default: *lo = 0; *hi = 0; return;
    }
}

// Transfer length for a sample rate: about 20 ms of data, a multiple of 16 KiB (16 - 256 KiB).
int transferBytes(double fsHz)
{
    const long n = std::lround(fsHz * 2 * 0.02 / 16384.0);
    return static_cast<int>(16384 * std::clamp(n, 1L, 16L));
}

// Output block length for a sample rate (samples, before decimation).
std::size_t blockSamples(double fsHz) { return fsHz >= 900000 ? 8064 : 2016; }

} // namespace

struct RtlSdrDevice::Xfer {
    RtlSdrDevice *dev = nullptr;
    std::unique_ptr<platform::UsbTransfer> t;
    std::uint8_t *mem = nullptr; // UsbDevice stream memory, or own_
    std::vector<std::uint8_t> own;
    int len = 0;
};

namespace rtlsdr {

Info info()
{
    std::lock_guard<std::mutex> l(gInfoM);
    return gCurrent ? gCurrent->snapshot() : Info{};
}

void setDirectSampling(DirectSampling mode) { gDirectSampling.store(static_cast<int>(mode)); }

DirectSampling directSampling() { return static_cast<DirectSampling>(gDirectSampling.load()); }

} // namespace rtlsdr

RtlSdrDevice::RtlSdrDevice(const DeviceContext &ctx) : ctx_(ctx), ring_(kRingBytes)
{
    if (ctx_.usb) bridge_.reset(new rtlsdr::Bridge(*ctx_.usb));
}

bool RtlSdrDevice::openHardware()
{
    if (!openLocked()) return false;
    // published to info() after the device lock is released (info() takes the two the other way)
    std::lock_guard<std::mutex> g(gInfoM);
    gCurrent = this;
    return true;
}

bool RtlSdrDevice::openLocked()
{
    std::lock_guard<std::mutex> l(m_);
    if (opened_ || openFailed_ || !bridge_) return opened_;

    // USB strings (the RTL-SDR Blog dongles are recognised by them): the indexes from the device
    // descriptor, 1 and 2 (the RTL2832U's own) if it cannot be read.
    std::uint8_t dd[18] = {};
    std::uint8_t iMan = 1, iProd = 2;
    if (ctx_.usb->controlTransfer(0x80, 6, 0x0100, 0, dd, sizeof dd, 1000) >= 16) {
        vid_ = static_cast<std::uint16_t>(dd[8] | dd[9] << 8);
        pid_ = static_cast<std::uint16_t>(dd[10] | dd[11] << 8);
        iMan = dd[14];
        iProd = dd[15];
    }
    char man[256] = {}, prod[256] = {};
    if (iMan && ctx_.usb->getStringDescriptorAscii(iMan, man, sizeof man) < 0) man[0] = '\0';
    if (iProd && ctx_.usb->getStringDescriptorAscii(iProd, prod, sizeof prod) < 0) prod[0] = '\0';

    if (bridge_->open(man, prod) != 0) {
        openFailed_ = true;
        logf(log::Level::Error, __func__, "RTL2832U not answering");
        return false;
    }
    opened_ = true;
    numGains_ = bridge_->tunerGains(gains_);
    logf(log::Level::Message, __func__, "%s%s%s, %s, %d gain steps", man, man[0] ? " " : "", prod,
         tunerName(bridge_->tuner()), numGains_);
    return true;
}

RtlSdrDevice::~RtlSdrDevice()
{
    {
        std::lock_guard<std::mutex> g(gInfoM);
        if (gCurrent == this) gCurrent = nullptr;
    }
    releaseHardware();
}

const ModelInfo &RtlSdrDevice::model() const { return *modelByHwVer(kHwRtlSdr); }

void RtlSdrDevice::writeDefaults(ipc::CmdMap &map) { writeDefaultParams(map, 0, 0.0, false); }

const sdrplay_api_RxChannelParamsT &RtlSdrDevice::rx() const { return ctx_.params->rxChannelA; }

void RtlSdrDevice::logf(log::Level l, const char *fn, const char *fmt, ...) const
{
    if (!ctx_.log) return;
    char buf[512];
    va_list ap;
    va_start(ap, fmt);
    std::vsnprintf(buf, sizeof buf, fmt, ap);
    va_end(ap);
    ctx_.log->log(l, fn, "%s", buf);
}

rtlsdr::Info RtlSdrDevice::snapshot() const
{
    // never waits for the device: while a command holds it (its USB transfers may need the thread
    // asking, as under WebUSB), the last snapshot is returned
    std::unique_lock<std::mutex> l(m_, std::try_to_lock);
    std::lock_guard<std::mutex> c(lastM_);
    if (l.owns_lock()) last_ = snapshotLocked();
    return last_;
}

rtlsdr::Info RtlSdrDevice::snapshotLocked() const
{
    rtlsdr::Info i;
    if (!opened_) return i;
    i.open = true;
    i.tuner = bridge_->tuner();
    i.tunerName = tunerName(i.tuner);
    if (const char *n = extraDeviceName(vid_, pid_)) i.deviceName = n;
    std::snprintf(i.manufacturer, sizeof i.manufacturer, "%s", bridge_->manufacturer());
    std::snprintf(i.product, sizeof i.product, "%s", bridge_->product());
    i.blogV4 = bridge_->blogV4();
    i.blogV4L = bridge_->blogV4L();
    i.numGains = numGains_;
    std::memcpy(i.gainsTenthDb, gains_, sizeof i.gainsTenthDb);
    tunerRange(i.tuner, &i.tunerMinHz, &i.tunerMaxHz);
    i.upconverter = i.blogV4;
    // HF from 500 kHz through the upconverter or the direct sampling input
    i.minHz = 500e3;
    i.directSamplingActive = bridge_->directSampling();
    i.tunerAgc = tunerAgc_;
    i.gainDb = gainDb_;
    i.fsHz = bridge_->exactSampleRate();
    return i;
}

// ------------------------------------------------------------------ parameters (under m_)

int RtlSdrDevice::wantedDirectSampling(double rfHz) const
{
    const int mode = gDirectSampling.load();
    const Tuner t = bridge_->tuner();
    if (t == Tuner::Unknown) return mode == static_cast<int>(rtlsdr::DirectSampling::Q) ? 2 : 1;
    if (mode == static_cast<int>(rtlsdr::DirectSampling::I)) return 1;
    if (mode == static_cast<int>(rtlsdr::DirectSampling::Q)) return 2;
    if (mode == static_cast<int>(rtlsdr::DirectSampling::Off) || bridge_->blogV4()) return 0;
    double lo = 0, hi = 0;
    tunerRange(t, &lo, &hi);
    return rfHz < lo ? 2 : 0;
}

sdrplay_api_ErrT RtlSdrDevice::applyFs(double fsHz)
{
    if (!rtlsdr::validSampleRate(fsHz)) {
        logf(log::Level::Error, __func__, "sample rate %.0f Hz not supported (225001 - 300000, 900001 - 3200000)", fsHz);
        return sdrplay_api_OutOfRange;
    }
    if (bridge_->setSampleRate(static_cast<std::uint32_t>(std::lround(fsHz))) != 0) return sdrplay_api_FsUpdateError;
    fsHz_ = fsHz;
    return sdrplay_api_Success;
}

sdrplay_api_ErrT RtlSdrDevice::applyRf(double rfHz)
{
    if (!(rfHz >= 0 && rfHz < 4294967295.0)) return sdrplay_api_OutOfRange;
    const int ds = wantedDirectSampling(rfHz);
    if (ds != bridge_->directSampling()) {
        bridge_->setDirectSampling(ds);
        // the tuner was initialised again (or stopped): its filter and gain are set again
        if (!ds) {
            applyBandwidth();
            applyGain(false);
        }
        logf(log::Level::Message, __func__, "direct sampling %s", ds == 0 ? "off" : ds == 1 ? "on, I input" : "on, Q input");
    }
    if (bridge_->setCenterFreq(static_cast<std::uint32_t>(std::lround(rfHz))) != 0) {
        logf(log::Level::Error, __func__, "%s cannot tune to %.0f Hz", tunerName(bridge_->tuner()), rfHz);
        return sdrplay_api_RfUpdateError;
    }
    rfHz_ = rfHz;
    return sdrplay_api_Success;
}

// The tuner's IF filter: the width asked for (bwType, kHz), never wider than the sample rate (a wider
// one lets in strong stations outside the sampled band, whose mixing products land inside it); 0 = the
// sample rate.
void RtlSdrDevice::applyBandwidth()
{
    const int kHz = static_cast<int>(rx().tunerParams.bwType);
    double hz = kHz > 0 ? kHz * 1000.0 : 0.0;
    if (hz > 0 && fsHz_ > 0) hz = std::min(hz, fsHz_);
    bridge_->setTunerBandwidth(static_cast<std::uint32_t>(std::lround(hz)));
}

void RtlSdrDevice::applyGain(bool post)
{
    const auto &g = rx().tunerParams.gain;
    const bool agc = rx().ctrlParams.agc.enable != sdrplay_api_AGC_DISABLE;
    double db = 0;
    const int s = std::clamp(static_cast<int>(g.LNAstate), 0, std::max(0, numGains_ - 1));
    if (numGains_ <= 1) {
        bridge_->setTunerGainMode(false);
    } else if (agc) {
        // the host AGC (RtlAgc) on manual gain, from the step chosen when it is switched on
        if (!tunerAgc_) agcIdx_ = numGains_ - 1 - s;
        agcIdx_ = std::clamp(agcIdx_, 0, numGains_ - 1);
        bridge_->setTunerGainMode(true);
        bridge_->setTunerGain(gains_[agcIdx_]);
        db = gains_[agcIdx_] / 10.0;
    } else {
        bridge_->setTunerGainMode(true);
        bridge_->setTunerGain(gains_[numGains_ - 1 - s]);
        db = gains_[numGains_ - 1 - s] / 10.0;
    }
    agcOn_ = agc && numGains_ > 1;
    agcReset_ = true;
    const bool changed = db != gainDb_ || agc != tunerAgc_;
    gainDb_ = db;
    tunerAgc_ = agc;
    auto &gv = ctx_.params->rxChannelA.tunerParams.gain.gainVals;
    gv.curr = static_cast<float>(db);
    gv.max = static_cast<float>(numGains_ > 0 ? gains_[numGains_ - 1] / 10.0 : 0.0);
    gv.min = static_cast<float>(numGains_ > 0 ? gains_[0] / 10.0 : 0.0);
    if (post && changed && ctx_.events) {
        sdrplay_api_EventParamsT p{};
        p.gainParams.gRdB = static_cast<unsigned>(g.gRdB);
        p.gainParams.lnaGRdB = 0;
        p.gainParams.currGain = db;
        ctx_.events->postEvent(sdrplay_api_GainChange, sdrplay_api_Tuner_A, p);
    }
}

// The host AGC's step (stream thread): RtlAgc's verdict on the block just taken, turned into the
// tuner's gain steps: a cut of at least one step and at least cutDb, a climb of the steps that fit
// in the headroom. Skipped while a command holds the device (the AGC measures afresh after).
void RtlSdrDevice::agcStep(std::size_t n, double fsHz)
{
    if (agcReset_.exchange(false)) agc_.reset();
    if (fsHz <= 0) return;
    const rtlsdr::RtlAgc::Decision d = agc_.block(raw_.data(), n, 1000.0 * static_cast<double>(n) / fsHz);
    if (d.cutDb <= 0 && d.headroomDb <= 0) return;
    std::unique_lock<std::mutex> l(m_, std::try_to_lock);
    if (!l.owns_lock() || !streaming_ || !agcOn_ || numGains_ <= 1 || bridge_->directSampling()) return;
    const int from = std::clamp(agcIdx_, 0, numGains_ - 1);
    int to = from;
    if (d.cutDb > 0) {
        while (to > 0 && (to == from || (gains_[from] - gains_[to]) < d.cutDb * 10.0)) --to;
    } else {
        while (to + 1 < numGains_ && gains_[to + 1] - gains_[from] <= d.headroomDb * 10.0) ++to;
    }
    if (to == from) return;
    agcIdx_ = to;
    bridge_->setTunerGain(gains_[to]);
    gainDb_ = gains_[to] / 10.0;
    ctx_.params->rxChannelA.tunerParams.gain.gainVals.curr = static_cast<float>(gainDb_);
    if (ctx_.events) {
        sdrplay_api_EventParamsT p{};
        p.gainParams.gRdB = static_cast<unsigned>(rx().tunerParams.gain.gRdB);
        p.gainParams.currGain = gainDb_;
        ctx_.events->postEvent(sdrplay_api_GainChange, sdrplay_api_Tuner_A, p);
    }
    std::lock_guard<std::mutex> dl(dspM_);
    grChanged_ = 1;
}

void RtlSdrDevice::applyBiasT() { bridge_->setBiasTee(ctx_.params->rxChannelA.rsp1aTunerParams.biasTEnable == 1); }

void RtlSdrDevice::stageDecimation()
{
    const auto &d = rx().ctrlParams.decimation;
    std::lock_guard<std::mutex> l(dspM_);
    stagedDec_ = dsp::updateDecimation(d.enable != 0, d.decimationFactor, d.wideBandSignal);
    decStaged_ = true;
}

// ------------------------------------------------------------------ commands

sdrplay_api_ErrT RtlSdrDevice::init()
{
    if (!openHardware()) return sdrplay_api_HwError;
    std::lock_guard<std::mutex> l(m_);
    if (!opened_ || !ctx_.params) return sdrplay_api_HwError;
    if (streaming_) return sdrplay_api_AlreadyInitialised;
    const auto &dev = ctx_.params->devParams;
    bridge_->setFreqCorrection(dev.ppm);
    sdrplay_api_ErrT e = applyFs(dev.fsFreq.fsHz);
    if (e != sdrplay_api_Success) return e;
    applyBandwidth();
    applyGain(false);
    e = applyRf(rx().tunerParams.rfFreq.rfHz);
    if (e != sdrplay_api_Success) return e;
    applyBiasT();
    bridge_->setAgcMode(false);
    stageDecimation();
    {
        std::lock_guard<std::mutex> d(dspM_);
        resetPending_ = true;
        grChanged_ = rfChanged_ = fsChanged_ = 0;
        sampleNum_ = 0;
    }
    {
        std::lock_guard<std::mutex> r(ringM_);
        rHead_ = rFill_ = 0;
        ++gen_;
    }
    if (ctx_.sink) ctx_.sink->restart();
    bridge_->resetBuffer();
    if (ctx_.usb) {
        e = startTransfers();
        if (e != sdrplay_api_Success) return e;
    }
    streaming_ = true;
    logf(log::Level::Message, __func__, "fs %.0f Hz (exact %.3f), rf %.0f Hz, gain %s", fsHz_, bridge_->exactSampleRate(),
         rfHz_, tunerAgc_ ? "auto" : "manual");
    return sdrplay_api_Success;
}

sdrplay_api_ErrT RtlSdrDevice::uninit()
{
    std::lock_guard<std::mutex> l(m_);
    if (!streaming_) return sdrplay_api_NotInitialised;
    streaming_ = false;
    stopTransfers();
    {
        std::lock_guard<std::mutex> r(ringM_);
        rHead_ = rFill_ = 0;
        ++gen_;
    }
    ringCv_.notify_all();
    return sdrplay_api_Success;
}

sdrplay_api_ErrT RtlSdrDevice::update(sdrplay_api_TunerSelectT tuner, sdrplay_api_ReasonForUpdateT reason,
                                      sdrplay_api_ReasonForUpdateExtension1T ext1)
{
    (void)tuner;
    (void)ext1;
    std::lock_guard<std::mutex> l(m_);
    if (!streaming_) return sdrplay_api_NotInitialised;
    const std::uint32_t r = static_cast<std::uint32_t>(reason);
    sdrplay_api_ErrT e = sdrplay_api_Success;
    bool gr = false, rf = false, fs = false;
    if (r & sdrplay_api_Update_Dev_Ppm) {
        bridge_->setFreqCorrection(ctx_.params->devParams.ppm);
        rf = true;
    }
    if (r & sdrplay_api_Update_Dev_Fs) {
        e = applyFs(ctx_.params->devParams.fsFreq.fsHz);
        if (e != sdrplay_api_Success) return e;
        fs = true;
    }
    if (r & (sdrplay_api_Update_Tuner_BwType | sdrplay_api_Update_Dev_Fs)) applyBandwidth();
    if (r & (sdrplay_api_Update_Tuner_Gr | sdrplay_api_Update_Ctrl_Agc)) {
        applyGain(true);
        gr = true;
    }
    // the direct sampling setting applies with any Update
    if ((r & sdrplay_api_Update_Tuner_Frf) || wantedDirectSampling(rx().tunerParams.rfFreq.rfHz) != bridge_->directSampling()) {
        e = applyRf(rx().tunerParams.rfFreq.rfHz);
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

sdrplay_api_ErrT RtlSdrDevice::internalUpdate(sdrplay_api_ReasonForInternalUpdateT reason)
{
    (void)reason;
    return sdrplay_api_Success;
}

void RtlSdrDevice::releaseHardware()
{
    std::lock_guard<std::mutex> l(m_);
    if (streaming_) {
        streaming_ = false;
        stopTransfers();
    }
    ringCv_.notify_all();
    if (opened_) {
        bridge_->setBiasTee(false);
        bridge_->close();
        opened_ = false;
    }
}

// ------------------------------------------------------------------ transfers

void RtlSdrDevice::transferDone(platform::UsbTransfer &t)
{
    Xfer *x = static_cast<Xfer *>(t.user);
    RtlSdrDevice *d = x->dev;
    if (t.status == platform::kXferCompleted && t.actualLength > 0) d->deliver(x->mem, static_cast<std::size_t>(t.actualLength));
    if (t.status == platform::kXferNoDevice) d->gone_ = true;
    if (d->xferActive_ && !d->gone_ && t.status != platform::kXferCancelled) {
        if (d->ctx_.usb->submitTransfer(t) == 0) return;
        d->gone_ = true;
    }
    --d->inFlight_;
}

sdrplay_api_ErrT RtlSdrDevice::startTransfers()
{
    const int len = transferBytes(fsHz_);
    xfers_.clear();
    gone_ = false;
    xferActive_ = true;
    for (int i = 0; i < kTransfers; ++i) {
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
        t.endpoint = kStreamEndpoint;
        t.timeoutMs = 0;
        t.buffer = x->mem;
        t.length = len;
        t.callback = &RtlSdrDevice::transferDone;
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

void RtlSdrDevice::stopTransfers()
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

void RtlSdrDevice::deliver(const std::uint8_t *data, std::size_t len)
{
    std::lock_guard<std::mutex> l(ringM_);
    const std::size_t cap = ring_.size();
    if (len > cap - rFill_) {
        ringDropped_ += len - (cap - rFill_);
        len = cap - rFill_;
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

void RtlSdrDevice::runStream(const std::atomic<bool> &kill)
{
    openHardware();
    while (!kill)
        if (!streamOnce(10)) platform::sleepMs(1);
}

bool RtlSdrDevice::streamOnce(std::uint32_t waitMs)
{
    std::size_t n = 0;
    std::uint32_t gen = 0;
    double fs = 0;
    {
        std::lock_guard<std::mutex> l(m_);
        if (!streaming_) return false;
        n = blockSamples(fsHz_);
        fs = fsHz_;
    }
    const std::size_t want = n * 2;
    raw_.resize(want);
    {
        std::unique_lock<std::mutex> l(ringM_);
        ringCv_.wait_for(l, std::chrono::milliseconds(waitMs), [&] { return rFill_ >= want; });
        if (rFill_ < want) return false;
        const std::size_t cap = ring_.size();
        for (std::size_t done = 0; done < want;) {
            const std::size_t k = std::min(want - done, cap - rHead_);
            std::memcpy(raw_.data() + done, ring_.data() + rHead_, k);
            done += k;
            rHead_ = (rHead_ + k) % cap;
        }
        rFill_ -= want;
        gen = gen_;
    }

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
    // 8-bit offset binary (127.5 = 0) to int16, full scale +-32640
    const std::uint8_t *p = raw_.data();
    for (std::size_t i = 0; i < n; ++i) {
        blk.xi[i] = static_cast<std::int16_t>(p[2 * i] * 256 - 32640);
        blk.xq[i] = static_cast<std::int16_t>(p[2 * i + 1] * 256 - 32640);
    }
    if (agcOn_) agcStep(n, fs);

    sdrplay_api_StreamCbParamsT cb{};
    std::uint32_t reset = 0;
    {
        std::lock_guard<std::mutex> d(dspM_);
        if (resetPending_) {
            dec_.init();
            reset = 1;
            resetPending_ = false;
        }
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
        if (current) ctx_.sink->publish(blk, cb, reset);
        else ctx_.sink->cancel(blk);
    }
    return true;
}

} // namespace device
} // namespace sdrplay
