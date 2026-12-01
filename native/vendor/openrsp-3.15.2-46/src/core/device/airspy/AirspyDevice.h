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

// Airspy R2 / Mini model (hwVer kHwAirspy, OPENRSP_EXTRA_DEVICES builds) behind the API's device
// commands. The parameters it reads and the outputs it writes are listed in AirspyInfo.h.
//
//   - Select: the protocol is opened at once (rates, packing, board ID, version, serial), so
//     info() describes the receiver before Init.
//   - Init, in airspy_rx's order: sample rate, packing, bias-T, gain, receiver on, bulk
//     transfers on endpoint 0x81 (16 of libairspy's length), frequency. The completions (the
//     service's USB event thread) fill a byte ring.
//   - The stream thread (runStream) takes the real 12-bit samples from the ring (unpacking the
//     packed format), converts them to I/Q at half the ADC rate as libairspy's INT16_IQ does
//     (third_party/airspy iqconverter_int16), scales them by 2 (saturating; a full-scale ADC
//     input gives about +-32767), resamples them to fsHz when that differs from the device rate,
//     runs the user decimation and publishes fixed-size blocks to the StreamSink.
//   - Update applies the changed parameters while streaming (a new device rate or packing
//     restarts the receiver); the next published block carries the grChanged / rfChanged /
//     fsChanged flags of what changed.
#pragma once

#include "core/device/Device.h"
#include "core/device/airspy/AirspyInfo.h"
#include "core/device/airspy/AirspyProtocol.h"
#include "core/dsp/Resampler.h"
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

class AirspyDevice final : public Device {
public:
    explicit AirspyDevice(const DeviceContext &ctx);
    ~AirspyDevice() override;

    const ModelInfo &model() const override;
    void writeDefaults(ipc::CmdMap &map) override;
    sdrplay_api_ErrT init() override;
    sdrplay_api_ErrT uninit() override;
    sdrplay_api_ErrT update(sdrplay_api_TunerSelectT tuner, sdrplay_api_ReasonForUpdateT reason,
                            sdrplay_api_ReasonForUpdateExtension1T ext1) override;
    sdrplay_api_ErrT internalUpdate(sdrplay_api_ReasonForInternalUpdateT reason) override;
    void releaseHardware() override;
    void runStream(const std::atomic<bool> &kill) override;

    // One pass of the stream thread: publishes at most one block. True if a block was published
    // (or dropped for want of a free slot). The tests drive it directly.
    bool streamOnce(std::uint32_t waitMs);
    // The info() snapshot of this device.
    airspy::Info snapshot() const;
    // Raw sample bytes delivered by the transport, in the device's current format (the tests feed
    // it without USB transfers). A delivery the ring cannot hold whole is dropped whole.
    void deliver(const std::uint8_t *data, std::size_t len);

    // The device rate for a requested rate: the lowest of the device's rates at or above fsHz,
    // 0 if none is.
    std::uint32_t deviceRateFor(double fsHz) const;

    static constexpr std::size_t kRingBytes = 8u << 20;
    static constexpr double kMinFsHz = 10e3;

private:
    struct Xfer;
    // The stream path's set-up, taken by the stream thread when the ring generation changes.
    struct Pipe {
        std::uint32_t deviceRate = 0;
        double fsHz = 0;
        bool packing = false;
        bool restart = false; // Init: the first block carries the reset flag, sample numbers from 0
    };
    static void transferDone(platform::UsbTransfer &t);

    // Under m_.
    sdrplay_api_ErrT checkRf(double rfHz) const;
    sdrplay_api_ErrT applyRf();
    void applyGain(bool post);
    void applyBiasT();
    void stageDecimation();
    // The stream path for the current rates and a new ring generation (data still in the ring is
    // dropped).
    void stagePipe(bool restart);
    sdrplay_api_ErrT startTransfers();
    void stopTransfers();
    const sdrplay_api_RxChannelParamsT &rx() const;
    void logf(log::Level l, const char *fn, const char *fmt, ...) const;

    // Stream thread only.
    void resetPipe(const Pipe &p);
    void convert(const std::uint8_t *raw, std::size_t bytes);

    DeviceContext ctx_;
    mutable std::mutex m_; // protocol, parameters, state
    mutable std::mutex lastM_;      // last_
    mutable airspy::Info last_;       // the last snapshot taken
    airspy::Info snapshotLocked() const; // m_ held
    std::unique_ptr<airspy::Protocol> proto_;
    bool opened_ = false;
    bool streaming_ = false;
    airspy::Board board_ = airspy::Board::Unknown;
    char serial_[32] = {};
    std::uint32_t rates_[8] = {}; // descending
    int numRates_ = 0;
    std::uint32_t deviceRate_ = 0;
    double fsHz_ = 0;
    double rfHz_ = 0;
    int gainStep_ = 0;
    int gainValue_ = 0; // libairspy's gain value (numGains - 1 - step), 0 while the AGC runs
    bool agc_ = false;
    airspy::GainMode appliedMode_ = airspy::GainMode::Linearity;

    // transfers (completion callbacks on the USB event thread)
    std::vector<std::unique_ptr<Xfer>> xfers_;
    std::atomic<bool> xferActive_{false};
    std::atomic<int> inFlight_{0};
    std::atomic<bool> gone_{false};
    std::atomic<int> xferGroup_{8}; // bytes per whole group of 4 (unpacked) or 8 (packed) samples

    // byte ring (transport -> stream thread)
    std::mutex ringM_;
    std::condition_variable ringCv_;
    std::vector<std::uint8_t> ring_;
    std::size_t rHead_ = 0, rFill_ = 0;
    std::uint64_t ringDropped_ = 0;
    std::uint32_t gen_ = 0; // bumped by Init / Uninit / a rate change: data of a previous stream is dropped
    Pipe stagedPipe_{};     // the stream path for the data of generation gen_

    // stream thread state
    std::mutex dspM_; // decimation and pipe staging, change flags
    dsp::DecimationSetting stagedDec_{};
    bool decStaged_ = false;
    int grChanged_ = 0, rfChanged_ = 0, fsChanged_ = 0;
    dsp::UserDecimator dec_;
    std::uint32_t sampleNum_ = 0;
    std::uint32_t pipeGen_ = ~0u;
    Pipe pipe_{};
    bool resetFlag_ = false; // the next published block is the first of a new stream
    void *conv_ = nullptr; // iqconverter_int16_t
    std::vector<dsp::Resampler> stages_;
    std::vector<std::uint8_t> raw_;
    std::vector<std::uint16_t> unpacked_;
    std::vector<std::int16_t> real_;
    std::vector<std::int16_t> ci_, cq_, ti_, tq_;
    std::vector<std::int16_t> fifoI_, fifoQ_;
    std::size_t fifoHead_ = 0;
    std::vector<std::int16_t> scratchI_, scratchQ_;
};

} // namespace device
} // namespace sdrplay
