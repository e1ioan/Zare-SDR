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

// Airspy HF+ model (hwVer kHwAirspyHf, OPENRSP_EXTRA_DEVICES builds): the HF+ Discovery and the
// HF+ Dual Port behind the API's device commands. The parameters it reads and the outputs it
// writes are listed in AirspyHfInfo.h.
//
//   - Select: the protocol is opened at once (rates, attenuator steps, calibration, serial,
//     version, bias-T outputs), so info() describes the receiver before Init.
//   - Init: device rate (the lowest at or above fsHz), frequency, AGC / attenuator / preamp,
//     bias-T; receiver on and 16 bulk transfers of 16 KiB on endpoint 0x81, whose completions
//     (the service's USB event thread) fill a byte ring with whole transfers.
//   - The stream thread (runStream) takes 4096-sample buffers from the ring, runs libairspyhf's
//     DSP on each (float I/Q), converts it to int16, resamples it to fsHz when that differs from
//     the device rate, runs the user decimation and publishes blocks to the StreamSink.
//   - Update applies the changed parameters while streaming; the next published block carries
//     the grChanged / rfChanged / fsChanged flags of what changed.
#pragma once

#include "core/device/Device.h"
#include "core/device/airspyhf/AirspyHfInfo.h"
#include "core/device/airspyhf/AirspyHfProtocol.h"
#include "core/dsp/Resampler.h"
#include "core/dsp/UserDecimator.h"
#include "core/log/Logger.h"

#include <atomic>
#include <condition_variable>
#include <functional>
#include <memory>
#include <mutex>
#include <vector>

namespace sdrplay {
namespace platform {
class UsbTransfer;
}
namespace device {

class AirspyHfDevice final : public Device {
public:
    explicit AirspyHfDevice(const DeviceContext &ctx);
    ~AirspyHfDevice() override;

    const ModelInfo &model() const override;
    void writeDefaults(ipc::CmdMap &map) override;
    sdrplay_api_ErrT init() override;
    sdrplay_api_ErrT uninit() override;
    sdrplay_api_ErrT update(sdrplay_api_TunerSelectT tuner, sdrplay_api_ReasonForUpdateT reason,
                            sdrplay_api_ReasonForUpdateExtension1T ext1) override;
    sdrplay_api_ErrT internalUpdate(sdrplay_api_ReasonForInternalUpdateT reason) override;
    void releaseHardware() override;
    void runStream(const std::atomic<bool> &kill) override;

    // One pass of the stream thread: publishes at most one block, converting one device buffer
    // from the ring first when fewer than a block's samples are waiting. True if anything was
    // done. The tests drive it directly.
    bool streamOnce(std::uint32_t waitMs);
    // The info() snapshot of this device.
    airspyhf::Info snapshot() const;
    // One whole transfer of (im, re) int16 pairs from the transport (the tests feed it without
    // USB transfers). Anything but kTransferBytes is dropped.
    void deliver(const std::uint8_t *data, std::size_t len);
    // Test hook: each device buffer's float I/Q as the library DSP left it (stream thread).
    void setFloatTap(std::function<void(const airspyhf_complex_float_t *, int)> fn) { floatTap_ = std::move(fn); }
    const airspyhf::Protocol *protocol() const { return proto_.get(); }

    static constexpr std::size_t kRingBytes = 2u << 20;
    // Output block length for a stream rate: about 4 ms, a multiple of 32, 128 - 4064 samples.
    static std::size_t blockSamples(double fsHz);

private:
    struct Xfer;
    static void transferDone(platform::UsbTransfer &t);

    // Under m_.
    sdrplay_api_ErrT applyFs(double fsHz);
    sdrplay_api_ErrT applyRf(double rfHz);
    void applyGain(bool post);
    void applySideSettings();
    void applyBiasT(bool on);
    void stageDecimation();
    sdrplay_api_ErrT startTransfers();
    void stopTransfers();
    const sdrplay_api_RxChannelParamsT &rx() const;
    void logf(log::Level l, const char *fn, const char *fmt, ...) const
#if defined(__GNUC__) || defined(__clang__)
        __attribute__((format(printf, 4, 5)))
#endif
        ;

    DeviceContext ctx_;
    mutable std::mutex m_; // protocol, parameters, state
    mutable std::mutex lastM_;      // last_
    mutable airspyhf::Info last_;       // the last snapshot taken
    airspyhf::Info snapshotLocked() const; // m_ held
    std::unique_ptr<airspyhf::Protocol> proto_;
    bool opened_ = false;
    bool streaming_ = false;
    double fsHz_ = 0;     // stream rate
    double devFsHz_ = 0;  // device rate
    double rfHz_ = 0;
    int attStep_ = 0;
    double gainDb_ = 0;
    bool agc_ = false;
    bool gainKnown_ = false;
    int preamp_ = -1;     // applied (-1 = not yet)
    int threshold_ = -1;  // applied while the AGC runs (-1 = not yet)
    bool biasT_ = false;

    // transfers (completion callbacks on the USB event thread)
    std::vector<std::unique_ptr<Xfer>> xfers_;
    std::atomic<bool> xferActive_{false};
    std::atomic<int> inFlight_{0};
    std::atomic<bool> gone_{false};

    // byte ring of whole transfers (transport -> stream thread)
    std::mutex ringM_;
    std::condition_variable ringCv_;
    std::vector<std::uint8_t> ring_;
    std::size_t rHead_ = 0, rFill_ = 0;
    std::uint64_t ringDropped_ = 0; // transfers
    std::uint32_t gen_ = 0; // bumped by Init / Uninit: data of a previous stream is dropped

    // stream thread state
    std::mutex dspM_; // decimation and resampler staging, change flags
    dsp::DecimationSetting stagedDec_{};
    bool decStaged_ = false;
    double stagedIn_ = 0, stagedOut_ = 0;
    bool rateStaged_ = false;
    bool resetPending_ = false;
    bool resetDone_ = false; // the stream thread cleared its state for the pending reset
    int grChanged_ = 0, rfChanged_ = 0, fsChanged_ = 0;
    dsp::UserDecimator dec_;
    dsp::Resampler rs_;
    std::size_t block_ = 2048;
    std::uint32_t sampleNum_ = 0;
    std::uint32_t pendGen_ = 0; // ring generation of the samples in outI_ / outQ_
    std::vector<std::uint8_t> raw_;
    std::vector<airspyhf_complex_float_t> fbuf_;
    std::vector<std::int16_t> ci_, cq_;     // a converted device buffer
    std::vector<std::int16_t> outI_, outQ_; // stream-rate samples waiting for a block
    std::vector<std::int16_t> scratchI_, scratchQ_;
    std::function<void(const airspyhf_complex_float_t *, int)> floatTap_;
};

} // namespace device
} // namespace sdrplay
