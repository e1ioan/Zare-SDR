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

// RTL-SDR model (hwVer kHwRtlSdr, OPENRSP_EXTRA_DEVICES builds): an RTL2832U and its tuner
// (E4000, FC0012, FC0013, FC2580, R820T / R820T2, R828D; RTL-SDR Blog V3, V4, V4L) behind the
// API's device commands. The parameters it reads and the outputs it writes are listed in
// RtlSdrInfo.h.
//
//   - Select: nothing is sent to the device; the stream thread then opens the bridge (baseband,
//     tuner probe), after which info() describes the receiver; Init waits for it.
//   - Init: sample rate, correction, frequency (direct sampling or the Blog V4 upconverter below
//     the tuner's range), IF filter, gain, bias-T; then bulk transfers on endpoint 0x81, whose
//     completions (the service's USB event thread) fill a byte ring.
//   - The stream thread (runStream) takes blocks from the ring, converts the 8-bit offset-binary
//     I/Q to int16, runs the user decimation and publishes them to the StreamSink.
//   - Update applies the changed parameters while streaming; the next published block carries
//     the grChanged / rfChanged / fsChanged flags of what changed.
#pragma once

#include "core/device/Device.h"
#include "core/device/rtlsdr/RtlAgc.h"
#include "core/device/rtlsdr/RtlSdrBridge.h"
#include "core/dsp/UserDecimator.h"
#include "core/log/Logger.h"

#include <atomic>
#include <condition_variable>
#include <memory>
#include <mutex>
#include <vector>

namespace sdrplay {
namespace platform {
class UsbTransfer;
}
namespace device {

class RtlSdrDevice final : public Device {
public:
    explicit RtlSdrDevice(const DeviceContext &ctx);
    ~RtlSdrDevice() override;

    const ModelInfo &model() const override;
    void writeDefaults(ipc::CmdMap &map) override;
    sdrplay_api_ErrT init() override;
    sdrplay_api_ErrT uninit() override;
    sdrplay_api_ErrT update(sdrplay_api_TunerSelectT tuner, sdrplay_api_ReasonForUpdateT reason,
                            sdrplay_api_ReasonForUpdateExtension1T ext1) override;
    sdrplay_api_ErrT internalUpdate(sdrplay_api_ReasonForInternalUpdateT reason) override;
    void releaseHardware() override;
    void runStream(const std::atomic<bool> &kill) override;

    // Powers the RTL2832U, probes and initialises the tuner (about a second over WebUSB). Runs at
    // the start of the stream thread, so the select returns before it; Init waits for it. True once
    // the receiver is open (also when it was already).
    bool openHardware();
    // One pass of the stream thread: publishes at most one block. True if a block was taken from
    // the ring (published or dropped). The tests drive it directly.
    bool streamOnce(std::uint32_t waitMs);
    // The info() snapshot of this device.
    rtlsdr::Info snapshot() const;
    // Bytes of 8-bit I/Q delivered by the transport (the tests feed it without USB transfers).
    void deliver(const std::uint8_t *data, std::size_t len);

    static constexpr std::size_t kRingBytes = 4u << 20;
    static constexpr int kTransfers = 16;

private:
    struct Xfer;
    static void transferDone(platform::UsbTransfer &t);

    // Under m_.
    sdrplay_api_ErrT applyFs(double fsHz);
    sdrplay_api_ErrT applyRf(double rfHz);
    void applyBandwidth();
    void applyGain(bool post);
    void applyBiasT();
    void stageDecimation();
    int wantedDirectSampling(double rfHz) const;
    sdrplay_api_ErrT startTransfers();
    void stopTransfers();
    const sdrplay_api_RxChannelParamsT &rx() const;
#if defined(__GNUC__)
    __attribute__((format(printf, 4, 5)))
#endif
    void logf(log::Level l, const char *fn, const char *fmt, ...) const;
    bool openLocked();

    DeviceContext ctx_;
    mutable std::mutex m_; // bridge, parameters, state
    mutable std::mutex lastM_;      // last_
    mutable rtlsdr::Info last_;       // the last snapshot taken
    rtlsdr::Info snapshotLocked() const; // m_ held
    std::unique_ptr<rtlsdr::Bridge> bridge_;
    bool opened_ = false;
    bool openFailed_ = false;
    bool streaming_ = false;
    double fsHz_ = 0;
    double rfHz_ = 0;
    double gainDb_ = 0;
    bool tunerAgc_ = false;
    int agcIdx_ = 0;                    // with the AGC on: the gain in use (gains_ index), under m_
    std::atomic<bool> agcOn_{false};    // the host AGC runs (RtlAgc)
    std::atomic<bool> agcReset_{false}; // a gain set from outside: the AGC measures afresh
    rtlsdr::RtlAgc agc_;                // stream thread
    void agcStep(std::size_t n, double fsHz); // stream thread
    int gains_[32] = {};
    int numGains_ = 0;
    std::uint16_t vid_ = 0, pid_ = 0; // from the device descriptor

    // transfers (completion callbacks on the USB event thread)
    std::vector<std::unique_ptr<Xfer>> xfers_;
    std::atomic<bool> xferActive_{false};
    std::atomic<int> inFlight_{0};
    std::atomic<bool> gone_{false};

    // byte ring (transport -> stream thread)
    std::mutex ringM_;
    std::condition_variable ringCv_;
    std::vector<std::uint8_t> ring_;
    std::size_t rHead_ = 0, rFill_ = 0;
    std::uint64_t ringDropped_ = 0;
    std::uint32_t gen_ = 0; // bumped by Init / Uninit: data of a previous stream is dropped

    // stream thread state
    std::mutex dspM_; // decimation staging, change flags
    dsp::DecimationSetting stagedDec_{};
    bool decStaged_ = false;
    bool resetPending_ = false;
    int grChanged_ = 0, rfChanged_ = 0, fsChanged_ = 0;
    dsp::UserDecimator dec_;
    std::uint32_t sampleNum_ = 0;
    std::vector<std::uint8_t> raw_;
    std::vector<std::int16_t> scratchI_, scratchQ_;
};

} // namespace device
} // namespace sdrplay
