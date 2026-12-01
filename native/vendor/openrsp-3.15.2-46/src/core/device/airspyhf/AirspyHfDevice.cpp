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

#include "core/device/airspyhf/AirspyHfDevice.h"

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

using airspyhf::Protocol;

// The selected Airspy HF+ whose info() the embedding client reads, and the side-channel settings.
std::mutex gInfoM;
const AirspyHfDevice *gCurrent = nullptr;
std::atomic<bool> gPreamp{false};
std::atomic<bool> gAgcHigh{false};

constexpr std::uint32_t kSlotWaitMs = 100;

// Float I/Q (full scale 1.0) to int16: x 32768, rounded to nearest, saturated to -32768 .. 32767.
std::int16_t toInt16(float v)
{
    const float r = std::nearbyint(v * 32768.0f);
    return static_cast<std::int16_t>(r > 32767.f ? 32767.f : r < -32768.f ? -32768.f : r);
}

bool rfInRange(double hz) { return (hz >= 0 && hz <= 31e6) || (hz >= 60e6 && hz <= 260e6); }

} // namespace

struct AirspyHfDevice::Xfer {
    AirspyHfDevice *dev = nullptr;
    std::unique_ptr<platform::UsbTransfer> t;
    std::uint8_t *mem = nullptr; // UsbDevice stream memory, or own
    std::vector<std::uint8_t> own;
};

namespace airspyhf {

Info info()
{
    std::lock_guard<std::mutex> l(gInfoM);
    return gCurrent ? gCurrent->snapshot() : Info{};
}

void setPreamp(bool on) { gPreamp.store(on); }

void setAgcThreshold(bool high) { gAgcHigh.store(high); }

} // namespace airspyhf

std::size_t AirspyHfDevice::blockSamples(double fsHz)
{
    const long n = std::lround(fsHz * 0.004 / 32.0);
    return static_cast<std::size_t>(32 * std::clamp(n, 4L, 127L));
}

AirspyHfDevice::AirspyHfDevice(const DeviceContext &ctx) : ctx_(ctx), ring_(kRingBytes)
{
    if (!ctx_.usb) return;
    proto_.reset(new Protocol(*ctx_.usb));
    {
        std::lock_guard<std::mutex> l(m_);
        if (proto_->open() != 0) {
            logf(log::Level::Error, __func__, "Airspy HF+ not answering (alternate setting 1)");
            return;
        }
        opened_ = true;
        const auto &id = proto_->partIdSerial();
        logf(log::Level::Message, __func__,
             "Airspy HF+ %08X%08X, %s, %zu rates, %zu attenuator steps, %d bias-T, calibration %d ppb", id.serial_no[0],
             id.serial_no[1], proto_->version(), proto_->rates().size(), proto_->attSteps().size(), proto_->biasTees(),
             static_cast<int>(proto_->calibrationPpb()));
    }
    // gInfoM is taken before m_ (info() -> snapshot())
    std::lock_guard<std::mutex> g(gInfoM);
    gCurrent = this;
}

AirspyHfDevice::~AirspyHfDevice()
{
    {
        std::lock_guard<std::mutex> g(gInfoM);
        if (gCurrent == this) gCurrent = nullptr;
    }
    releaseHardware();
}

const ModelInfo &AirspyHfDevice::model() const { return *modelByHwVer(kHwAirspyHf); }

void AirspyHfDevice::writeDefaults(ipc::CmdMap &map)
{
    writeDefaultParams(map, 0, 0.0, false);
    // the device's first (default) rate
    std::lock_guard<std::mutex> l(m_);
    map.devParams.fsFreq.fsHz = opened_ ? proto_->rates()[0] : Protocol::kDefaultRate;
}

const sdrplay_api_RxChannelParamsT &AirspyHfDevice::rx() const { return ctx_.params->rxChannelA; }

void AirspyHfDevice::logf(log::Level l, const char *fn, const char *fmt, ...) const
{
    if (!ctx_.log) return;
    char buf[512];
    va_list ap;
    va_start(ap, fmt);
    std::vsnprintf(buf, sizeof buf, fmt, ap);
    va_end(ap);
    ctx_.log->log(l, fn, "%s", buf);
}

airspyhf::Info AirspyHfDevice::snapshot() const
{
    // never waits for the device: while a command holds it (its USB transfers may need the thread
    // asking, as under WebUSB), the last snapshot is returned
    std::unique_lock<std::mutex> l(m_, std::try_to_lock);
    std::lock_guard<std::mutex> c(lastM_);
    if (l.owns_lock()) last_ = snapshotLocked();
    return last_;
}

airspyhf::Info AirspyHfDevice::snapshotLocked() const
{
    airspyhf::Info i;
    if (!opened_) return i;
    i.open = true;
    std::snprintf(i.version, sizeof i.version, "%s", proto_->version());
    const auto &id = proto_->partIdSerial();
    std::snprintf(i.serial, sizeof i.serial, "%08X%08X", id.serial_no[0], id.serial_no[1]);
    std::vector<std::uint32_t> r = proto_->rates();
    std::sort(r.begin(), r.end(), [](std::uint32_t a, std::uint32_t b) { return a > b; });
    i.numRates = static_cast<int>(std::min<std::size_t>(r.size(), 16));
    for (int k = 0; k < i.numRates; ++k) i.rates[k] = r[static_cast<std::size_t>(k)];
    i.maxFsHz = r.empty() ? 0 : r[0];
    const auto &att = proto_->attSteps();
    i.numGains = static_cast<int>(std::min<std::size_t>(att.size(), 16));
    for (int k = 0; k < i.numGains; ++k) i.attDb[k] = att[static_cast<std::size_t>(k)];
    i.biasTees = proto_->biasTees();
    i.preamp = preamp_ >= 0 ? preamp_ != 0 : gPreamp.load();
    i.agc = agc_;
    i.agcHighThreshold = gAgcHigh.load();
    i.lowIf = proto_->lowIf();
    i.fsHz = fsHz_;
    i.deviceFsHz = devFsHz_ > 0 ? devFsHz_ : proto_->currentRate();
    return i;
}

// ------------------------------------------------------------------ parameters (under m_)

sdrplay_api_ErrT AirspyHfDevice::applyFs(double fsHz)
{
    const auto &rates = proto_->rates();
    int best = -1;
    for (std::size_t k = 0; k < rates.size(); ++k)
        if (rates[k] + 0.5 >= fsHz && (best < 0 || rates[k] < rates[static_cast<std::size_t>(best)])) best = static_cast<int>(k);
    if (!(fsHz > 0) || best < 0) {
        logf(log::Level::Error, __func__, "sample rate %.0f Hz not supported (above 0, up to the device's highest)", fsHz);
        return sdrplay_api_OutOfRange;
    }
    if (proto_->setSampleRate(static_cast<std::uint32_t>(best)) != 0) return sdrplay_api_FsUpdateError;
    const double dev = rates[static_cast<std::size_t>(best)];
    fsHz_ = fsHz;
    devFsHz_ = dev;
    std::lock_guard<std::mutex> d(dspM_);
    stagedIn_ = dev;
    stagedOut_ = std::fabs(fsHz - dev) < 0.5 ? dev : fsHz;
    rateStaged_ = true;
    return sdrplay_api_Success;
}

sdrplay_api_ErrT AirspyHfDevice::applyRf(double rfHz)
{
    if (!rfInRange(rfHz)) {
        logf(log::Level::Error, __func__, "%.0f Hz outside 0 - 31 MHz and 60 - 260 MHz", rfHz);
        return sdrplay_api_OutOfRange;
    }
    if (proto_->setFreq(rfHz) != 0) return sdrplay_api_RfUpdateError;
    rfHz_ = rfHz;
    return sdrplay_api_Success;
}

// airspyhf_rx's order: AGC; its threshold while it runs, else the attenuator; the preamp.
void AirspyHfDevice::applyGain(bool post)
{
    const auto &g = rx().tunerParams.gain;
    const auto &att = proto_->attSteps();
    const int n = static_cast<int>(att.size());
    const bool agc = rx().ctrlParams.agc.enable != sdrplay_api_AGC_DISABLE;
    const int step = std::clamp(static_cast<int>(g.LNAstate), 0, n > 0 ? n - 1 : 0);
    proto_->setHfAgc(agc ? 1 : 0);
    if (agc) {
        threshold_ = gAgcHigh.load() ? 1 : 0;
        proto_->setHfAgcThreshold(static_cast<std::uint8_t>(threshold_));
    } else {
        threshold_ = -1;
        proto_->setHfAtt(static_cast<std::uint8_t>(step));
    }
    preamp_ = gPreamp.load() ? 1 : 0;
    proto_->setHfLna(static_cast<std::uint8_t>(preamp_));
    const double db = agc || n == 0 ? 0.0 : -static_cast<double>(att[static_cast<std::size_t>(step)]);
    const bool changed = !gainKnown_ || db != gainDb_ || agc != agc_;
    gainKnown_ = true;
    gainDb_ = db;
    agc_ = agc;
    attStep_ = step;
    auto &gv = ctx_.params->rxChannelA.tunerParams.gain.gainVals;
    gv.curr = static_cast<float>(db);
    gv.max = 0.0f;
    gv.min = n > 0 ? -att[static_cast<std::size_t>(n - 1)] : 0.0f;
    if (post && changed && ctx_.events) {
        sdrplay_api_EventParamsT p{};
        p.gainParams.gRdB = static_cast<unsigned>(g.gRdB);
        p.gainParams.lnaGRdB = 0;
        p.gainParams.currGain = db;
        ctx_.events->postEvent(sdrplay_api_GainChange, sdrplay_api_Tuner_A, p);
    }
}

// The preamp and the AGC threshold (setPreamp / setAgcThreshold) where they changed.
void AirspyHfDevice::applySideSettings()
{
    const int pre = gPreamp.load() ? 1 : 0;
    if (pre != preamp_) {
        preamp_ = pre;
        proto_->setHfLna(static_cast<std::uint8_t>(pre));
    }
    const int thr = gAgcHigh.load() ? 1 : 0;
    if (agc_ && thr != threshold_) {
        threshold_ = thr;
        proto_->setHfAgcThreshold(static_cast<std::uint8_t>(thr));
    }
}

void AirspyHfDevice::applyBiasT(bool on)
{
    if (proto_->biasTees() <= 0) return;
    proto_->setBiasTee(on ? 1 : 0);
    biasT_ = on;
}

void AirspyHfDevice::stageDecimation()
{
    const auto &d = rx().ctrlParams.decimation;
    std::lock_guard<std::mutex> l(dspM_);
    stagedDec_ = dsp::updateDecimation(d.enable != 0, d.decimationFactor, d.wideBandSignal);
    decStaged_ = true;
}

// ------------------------------------------------------------------ commands

sdrplay_api_ErrT AirspyHfDevice::init()
{
    std::lock_guard<std::mutex> l(m_);
    if (!opened_ || !ctx_.params) return sdrplay_api_HwError;
    if (streaming_) return sdrplay_api_AlreadyInitialised;
    const auto &dev = ctx_.params->devParams;
    proto_->setCorrectionPpm(dev.ppm, false);
    sdrplay_api_ErrT e = applyFs(dev.fsFreq.fsHz);
    if (e != sdrplay_api_Success) return e;
    e = applyRf(rx().tunerParams.rfFreq.rfHz);
    if (e != sdrplay_api_Success) return e;
    gainKnown_ = false;
    applyGain(false);
    applyBiasT(ctx_.params->rxChannelA.rsp1aTunerParams.biasTEnable == 1);
    stageDecimation();
    {
        std::lock_guard<std::mutex> d(dspM_);
        resetPending_ = true;
        resetDone_ = false;
        grChanged_ = rfChanged_ = fsChanged_ = 0;
        sampleNum_ = 0;
    }
    {
        std::lock_guard<std::mutex> r(ringM_);
        rHead_ = rFill_ = 0;
        ++gen_;
    }
    if (ctx_.sink) ctx_.sink->restart();
    if (proto_->start() != 0) {
        logf(log::Level::Error, __func__, "receiver mode not accepted");
        return sdrplay_api_HwError;
    }
    if (ctx_.usb) {
        e = startTransfers();
        if (e != sdrplay_api_Success) {
            proto_->stop();
            return e;
        }
    }
    streaming_ = true;
    logf(log::Level::Message, __func__, "fs %.0f Hz (device %.0f Hz%s), rf %.0f Hz (LO %u kHz), %s", fsHz_, devFsHz_,
         proto_->lowIf() ? ", low IF" : "", rfHz_, proto_->loKhz(), agc_ ? "AGC" : "manual attenuation");
    return sdrplay_api_Success;
}

sdrplay_api_ErrT AirspyHfDevice::uninit()
{
    std::lock_guard<std::mutex> l(m_);
    if (!streaming_) return sdrplay_api_NotInitialised;
    streaming_ = false;
    proto_->stop();
    stopTransfers();
    {
        std::lock_guard<std::mutex> r(ringM_);
        rHead_ = rFill_ = 0;
        ++gen_;
    }
    ringCv_.notify_all();
    return sdrplay_api_Success;
}

sdrplay_api_ErrT AirspyHfDevice::update(sdrplay_api_TunerSelectT tuner, sdrplay_api_ReasonForUpdateT reason,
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
        e = applyFs(ctx_.params->devParams.fsFreq.fsHz);
        if (e != sdrplay_api_Success) return e;
        fs = true;
    }
    if (r & sdrplay_api_Update_Dev_Ppm) {
        proto_->setCorrectionPpm(ctx_.params->devParams.ppm);
        rf = true;
    }
    if (r & sdrplay_api_Update_Tuner_Frf) {
        e = applyRf(rx().tunerParams.rfFreq.rfHz);
        if (e != sdrplay_api_Success) return e;
        rf = true;
    }
    if (r & (sdrplay_api_Update_Tuner_Gr | sdrplay_api_Update_Ctrl_Agc)) {
        applyGain(true);
        gr = true;
    } else {
        applySideSettings();
    }
    if (r & sdrplay_api_Update_Rsp1a_BiasTControl) applyBiasT(ctx_.params->rxChannelA.rsp1aTunerParams.biasTEnable == 1);
    if (r & sdrplay_api_Update_Ctrl_Decimation) stageDecimation();
    std::lock_guard<std::mutex> d(dspM_);
    grChanged_ |= gr;
    rfChanged_ |= rf;
    fsChanged_ |= fs;
    return sdrplay_api_Success;
}

sdrplay_api_ErrT AirspyHfDevice::internalUpdate(sdrplay_api_ReasonForInternalUpdateT reason)
{
    (void)reason;
    return sdrplay_api_Success;
}

void AirspyHfDevice::releaseHardware()
{
    std::lock_guard<std::mutex> l(m_);
    if (streaming_) {
        streaming_ = false;
        proto_->stop();
        stopTransfers();
    }
    ringCv_.notify_all();
    if (opened_) {
        applyBiasT(false);
        opened_ = false;
    }
}

// ------------------------------------------------------------------ transfers

void AirspyHfDevice::transferDone(platform::UsbTransfer &t)
{
    Xfer *x = static_cast<Xfer *>(t.user);
    AirspyHfDevice *d = x->dev;
    if (t.status == platform::kXferCompleted && t.actualLength > 0) d->deliver(x->mem, static_cast<std::size_t>(t.actualLength));
    if (t.status == platform::kXferNoDevice) d->gone_ = true;
    if (d->xferActive_ && !d->gone_ && t.status != platform::kXferCancelled) {
        if (d->ctx_.usb->submitTransfer(t) == 0) return;
        d->gone_ = true;
    }
    --d->inFlight_;
}

sdrplay_api_ErrT AirspyHfDevice::startTransfers()
{
    xfers_.clear();
    gone_ = false;
    xferActive_ = true;
    for (int i = 0; i < Protocol::kTransfers; ++i) {
        std::unique_ptr<Xfer> x(new Xfer);
        x->dev = this;
        x->t = ctx_.usb->allocTransfer(0);
        if (!x->t) break;
        x->mem = ctx_.usb->allocStreamMemory(Protocol::kTransferBytes);
        if (!x->mem) {
            x->own.resize(Protocol::kTransferBytes);
            x->mem = x->own.data();
        }
        platform::UsbTransfer &t = *x->t;
        t.type = platform::UsbTransferType::Bulk;
        t.endpoint = Protocol::kEndpoint;
        t.timeoutMs = 0;
        t.buffer = x->mem;
        t.length = Protocol::kTransferBytes;
        t.callback = &AirspyHfDevice::transferDone;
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

void AirspyHfDevice::stopTransfers()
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
            if (x->own.empty() && x->mem) ctx_.usb->freeStreamMemory(x->mem, Protocol::kTransferBytes);
    }
    xfers_.clear();
}

void AirspyHfDevice::deliver(const std::uint8_t *data, std::size_t len)
{
    std::lock_guard<std::mutex> l(ringM_);
    const std::size_t cap = ring_.size();
    // whole transfers only (libairspyhf takes a transfer only when it is complete)
    if (len != static_cast<std::size_t>(Protocol::kTransferBytes) || len > cap - rFill_) {
        ++ringDropped_;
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

void AirspyHfDevice::runStream(const std::atomic<bool> &kill)
{
    while (!kill)
        if (!streamOnce(10)) platform::sleepMs(1);
}

bool AirspyHfDevice::streamOnce(std::uint32_t waitMs)
{
    {
        std::lock_guard<std::mutex> l(m_);
        if (!streaming_) return false;
    }
    {
        std::lock_guard<std::mutex> d(dspM_);
        if (rateStaged_) {
            rs_.configure(stagedIn_, stagedOut_);
            block_ = blockSamples(stagedOut_);
            outI_.clear();
            outQ_.clear();
            rateStaged_ = false;
        }
        // a new stream: filters and the waiting samples cleared once, before its first block
        if (resetPending_ && !resetDone_) {
            dec_.init();
            rs_.reset();
            outI_.clear();
            outQ_.clear();
            resetDone_ = true;
        }
    }
    const std::size_t blk = block_;
    std::uint32_t gen = 0;
    bool took = false;
    if (outI_.size() < blk) {
        const std::size_t want = Protocol::kTransferBytes;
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
        took = true;
        if (gen != pendGen_) {
            outI_.clear();
            outQ_.clear();
            rs_.reset();
            pendGen_ = gen;
        }
        const int n = Protocol::kSamplesPerTransfer;
        fbuf_.resize(static_cast<std::size_t>(n));
        proto_->convert(raw_.data(), fbuf_.data(), n);
        if (floatTap_) floatTap_(fbuf_.data(), n);
        ci_.resize(static_cast<std::size_t>(n));
        cq_.resize(static_cast<std::size_t>(n));
        for (int i = 0; i < n; ++i) {
            ci_[static_cast<std::size_t>(i)] = toInt16(fbuf_[static_cast<std::size_t>(i)].re);
            cq_[static_cast<std::size_t>(i)] = toInt16(fbuf_[static_cast<std::size_t>(i)].im);
        }
        rs_.process(ci_.data(), cq_.data(), static_cast<std::size_t>(n), outI_, outQ_);
    } else {
        std::lock_guard<std::mutex> r(ringM_);
        gen = gen_;
        if (gen != pendGen_) {
            outI_.clear();
            outQ_.clear();
            return true;
        }
    }
    if (outI_.size() < blk) return took;

    StreamBlock b;
    const bool pub = ctx_.sink && ctx_.sink->acquire(b, kSlotWaitMs);
    if (!pub) {
        scratchI_.resize(blk);
        scratchQ_.resize(blk);
        b.xi = scratchI_.data();
        b.xq = scratchQ_.data();
        b.xiReadable = blk;
        b.xqReadable = blk;
    }
    std::memcpy(b.xi, outI_.data(), blk * sizeof(std::int16_t));
    std::memcpy(b.xq, outQ_.data(), blk * sizeof(std::int16_t));
    outI_.erase(outI_.begin(), outI_.begin() + static_cast<std::ptrdiff_t>(blk));
    outQ_.erase(outQ_.begin(), outQ_.begin() + static_cast<std::ptrdiff_t>(blk));

    sdrplay_api_StreamCbParamsT cb{};
    std::uint32_t resetFlag = 0;
    {
        std::lock_guard<std::mutex> d(dspM_);
        if (resetPending_) {
            resetFlag = 1;
            resetPending_ = false;
            resetDone_ = false;
        }
        if (decStaged_) {
            dec_.setActive(stagedDec_);
            decStaged_ = false;
        }
        std::uint32_t out = static_cast<std::uint32_t>(blk);
        if (dec_.enabled()) {
            const dsp::BlockBuffers bb{b.xi, b.xq, b.xiReadable, b.xqReadable};
            dec_.run(bb, out, resetFlag != 0, false);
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
        if (current) ctx_.sink->publish(b, cb, resetFlag);
        else ctx_.sink->cancel(b);
    }
    return true;
}

} // namespace device
} // namespace sdrplay
