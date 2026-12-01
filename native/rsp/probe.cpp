// SPDX-License-Identifier: GPL-3.0-or-later
#include "probe.h"
#include "core/dsp/Packet.h"
#include "firmware_image.h"
#include <algorithm>
#include <chrono>
#include <stdexcept>
using namespace sdrplay;
namespace zare::rsp {
void Config::validate(Profile profile) const {
    const auto& board = limitsFor(profile);
    acquisitionMode(rate);
    const int maxLna = board.maxLnaAt(hz);
    if (lna < 0 || lna > maxLna || ifReduction < 20 || ifReduction > 59)
        throw std::invalid_argument("Invalid RSP LNA state or IF gain reduction for this band");
}
void Config::validateFm(bool biasT) const {
    if (rate != 2000000 || hz < 87500000 || hz > 108000000 ||
        lna != 3 || ifReduction != 50 || biasT || autoIf)
        throw std::invalid_argument(
            "RSP Radio FM requires 87.5–108 MHz, 2.000 MS/s, LNA 3, IF reduction 50 dB and bias-T off");
}
Probe::Probe() : transport_(usbTransport(cancelled_)) {}
Probe::Probe(std::unique_ptr<Transport> transport) : transport_(std::move(transport)) {}
Probe::~Probe() { try { close(); } catch (...) {} }
void Probe::checkOwner() const {
    if (owner_ != std::thread::id{} && owner_ != std::this_thread::get_id())
        throw std::logic_error("Probe operation must run on acquisition owner");
}
void Probe::checkCancel() const { if (cancelled()) throw std::runtime_error("Probe cancelled"); }
Identity Probe::openQualified(int fd, Profile profile) {
    checkOwner();
    if (opened_ || terminal_) throw std::logic_error("Probe is single-use");
    const auto& board = limitsFor(profile);
    owner_ = std::this_thread::get_id(); checkCancel();
    Identity id = transport_->open(fd); opened_ = true;
    if (id.vid != 0x1df7 || id.pid != board.pid)
        throw std::invalid_argument("USB identity does not match selected RSP model");
    if (profile == Profile::QualifiedRsp1b &&
        (!id.bulk81Alt3 || (id.bcd != 0x0200 && id.bcd != 0x0300 && id.bcd != 0x0301)))
        throw std::invalid_argument("Unqualified RSP1B descriptor version or endpoint; collect report only");
    profile_ = profile;
    checkCancel(); return id;
}
void Probe::open(int fd, Profile profile, Config config) {
    config.validate(profile);
    openStream(fd, profile, config);
}
void Probe::openFm(int fd, Profile profile, Config config, bool biasT) {
    config.validateFm(biasT);
    openStream(fd, profile, config);
    fmOnly_ = true;
}
void Probe::openStream(int fd, Profile profile, const Config& config) {
    const auto id = openQualified(fd, profile);
    if (id.bcd == 0x0200) throw std::runtime_error("ROM loader: explicit volatile firmware load and new permission required");
    if (!id.bulk81Alt3) throw std::runtime_error("Firmware lacks interface 0 alt 3 bulk IN 0x81; identify before proceeding");
    try {
        packets_->setFormat(acquisitionMode(config.rate).wireFormat);
        startProtocol(config);
    } catch (...) {
        close();
        throw;
    }
}
void Probe::startProtocol(const Config& config) {
    checkCancel();
    const auto& mode = acquisitionMode(config.rate);
    protocolIoFailed_ = false; error_.clear();
    const auto gapsBefore = packets_->stats().counterGapSamples;
    device::writeDefaultParams(params_, 0, 0, false);
    auto& d = params_.devParams; auto& r = params_.rxChannelA;
    d.fsFreq.fsHz = mode.rate; d.mode = sdrplay_api_BULK;
    d.rsp1aParams.rfNotchEnable = 0; d.rsp1aParams.rfDabNotchEnable = 0;
    r.tunerParams.rfFreq.rfHz = double(config.hz);
    r.tunerParams.ifType = sdrplay_api_IF_Zero;
    r.tunerParams.bwType = mode.filter;
    r.tunerParams.gain.LNAstate = uint8_t(config.lna); r.tunerParams.gain.gRdB = config.ifReduction;
    r.ctrlParams.agc.enable = sdrplay_api_AGC_DISABLE;
    r.ctrlParams.dcOffset.DCenable = 0; r.ctrlParams.dcOffset.IQenable = 0;
    r.ctrlParams.decimation.enable = 0; r.ctrlParams.decimation.decimationFactor = 1;
    r.rsp1aTunerParams.biasTEnable = 0;
    auto& io = static_cast<device::rsp1b::Io&>(*this);
    if (profile_ == Profile::QualifiedRsp1b)
        protocol_ = std::make_unique<ProtocolB>(&d, &r, &params_.internal.params, io);
    else
        protocol_ = std::make_unique<ProtocolA>(255, &d, &r, &params_.internal.params, io);
    const int result = std::visit([](auto& protocol) {
        protocol->select();
        return protocol->init();
    }, protocol_);
    protocolStarted_ = result == 0;
    // Several upstream flush/control helpers intentionally ignore return codes.
    // A probe must not report successful initialization after a failed I/O.
    if (result != 0 || protocolIoFailed_)
        throw std::runtime_error("RSP init failed: " + (error_.empty() ? std::to_string(result) : error_));
    const auto& fs = std::visit([](auto& p) -> const device::rsp1b::FsState& {
        return p->fsState();
    }, protocol_);
    dsp::PacketFormat programmedFormat;
    if (!dsp::formatForSpp(fs.spp, true, programmedFormat) || programmedFormat != mode.wireFormat ||
        fs.spp != static_cast<int>(packets_->packetSamples()) || fs.alt != 3 ||
        fs.fsMHz != mode.rate / 1e6 || r.tunerParams.bwType != mode.filter)
        throw std::runtime_error("Unexpected RSP rate, packet format, alternate or tuner filter");
    checkCancel();
    startupCounterGaps_ += packets_->stats().counterGapSamples - gapsBefore;
    preview_.reset();
    config_ = config;
    tunerBandwidthHz_ = static_cast<int>(r.tunerParams.bwType) * 1000;
    autoIf_.reset(config.autoIf, config.rate, config.ifReduction, startupGrToggle_);
}
void Probe::armed(device::rsp1b::Change c, bool toggle, bool) {
    if (c == device::rsp1b::Change::Gr) {
        armedGrToggle_ = toggle;
        grArmed_ = true;
    }
}
void Probe::updateAutoIf(const Block& b) {
    if (!config_.autoIf) return;
    const bool wasPending = autoIf_.state == AutoIf::Pending;
    // A gap while a write is outstanding makes confirmation ambiguous.
    if (wasPending && (b.flags & (CounterGap | UnknownGap | QueueGap))) autoIf_.hold();
    for (size_t i = 0; i < b.count / packets_->packetSamples(); ++i) {
        const auto bits = b.toggles[i];
        const device::rsp1b::ToggleBits t{bool(bits & 0x20), bool(bits & 0x40), bool(bits & 0x80)};
        std::visit([&](auto& p) { p->onPacketToggles(t); }, protocol_);
        autoIf_.observe(t.gr);
    }
    const int gain = autoIf_.evaluate(b, wasPending);
    if (gain < 0) return;
    checkCancel();
    grArmed_ = false;
    const int rc = std::visit([&](auto& p) { return p->applyAgcGain(gain); }, protocol_);
    // A partial USB programming failure is not a successful or confirmed gain.
    if (protocolIoFailed_ || (rc != 0 && rc != sdrplay_api_GainUpdateError))
        throw std::runtime_error("RSP automatic IF programming failed");
    if (rc != 0 || !grArmed_) autoIf_.hold();
    else autoIf_.issued(gain, armedGrToggle_);
}
bool Probe::read(Block& b) {
    checkOwner(); checkCancel();
    if (!protocolStarted_ || protocolIoFailed_ || terminal_)
        throw std::logic_error("Probe not streaming");
    const auto end = std::chrono::steady_clock::now() + std::chrono::milliseconds(100);
    do {
        if (transport_->gone()) throw std::runtime_error("USB detached or transfer failed");
        auto started = std::chrono::steady_clock::now();
        bool got = packets_->read(b);
        ownerProcessingNs_ += std::chrono::duration_cast<std::chrono::nanoseconds>(
            std::chrono::steady_clock::now() - started).count();
        if (got) { b.flags |= deliveryFlags_; deliveryFlags_ = 0; updateAutoIf(b); return true; }
        sleepMs(1); checkCancel();
    } while (std::chrono::steady_clock::now() < end);
    return false;
}
void Probe::configure(Config config) {
    checkOwner();
    if (fmOnly_) config.validateFm(false);
    else config.validate(profile_);
    checkCancel();
    if (!protocolStarted_ || protocolIoFailed_ || terminal_)
        throw std::logic_error("Probe not streaming");
    if (config.rate != config_.rate)
        throw std::invalid_argument("Changing RSP hardware sample rate requires a new session");
    if (config == config_) return;
    // Reinitialize explicitly rather than race asynchronous toggle acknowledgements.
    // This prototype never reports a live retune as seamless.
    try {
        protocolStarted_ = false;
        const int stopped = std::visit([](auto& p) { return p->uninit(); }, protocol_);
        if (stopped != 0 || protocolIoFailed_)
            throw std::runtime_error("RSP stop before configure failed");
        transport_->stop();
        std::visit([](auto& p) { p.reset(); }, protocol_);
        startProtocol(config);
        deliveryFlags_ |= Reconfigured | UnknownGap;
    } catch (...) {
        close();
        throw;
    }
}
void Probe::close() {
    checkOwner(); if (terminal_) return;
    cleaning_ = true;
    transport_->stop();
    if (std::visit([](auto& p) { return bool(p); }, protocol_)) {
        // Init can start the device before it sets the protocol's streaming state.
        // In that case release() skips STOP, so explicitly retire the partial stream.
        if (!protocolStarted_ && rxMayBeRunning_) {
            controlStop();
            stream(device::rsp1b::StreamOp::Flush);
        }
        std::visit([](auto& p) { p->release(); p.reset(); }, protocol_);
    }
    transport_->close();
    packets_->restart();
    opened_ = false; protocolStarted_ = false; terminal_ = true; cleaning_ = false;
}
void Probe::controlStop() {
    const int result = transport_->control(0x40, device::rsp1a::kReqStop, 0, 0, nullptr, 0);
    if (result == 0) rxMayBeRunning_ = false;
}
int Probe::control(device::rsp1b::ControlTransfer& t) {
    auto result = [this](bool ok) { if (!ok) { protocolIoFailed_ = true; if (error_.empty()) error_ = "USB control failed or refused"; } return ok ? 0 : 1; };
    if (cancelled() && !cleaning_) return result(false);
    // Never EEPROM writes, identity writes, other-model GPIO or undocumented requests.
    if (t.bmRequestType == 0x01 && t.bRequest == 0x0b) return result(transport_->alternate(t.wValue) == 0);
    if (t.bRequest != 0x41 && t.bRequest != 0x42 && t.bRequest != 0x43 &&
        t.bRequest != 0x45 && t.bRequest != 0x48 && t.bRequest != 0x49) return result(false);
    if (t.wLength > t.data.size()) return result(false);
    // RSP1B uses GPIOA bit 1, not the RSP1A GPIOB bit 4.
    // Refuse even a transient bias-T enable request on this experimental profile.
    if (profile_ == Profile::QualifiedRsp1b && t.bmRequestType == 0x40 &&
        t.bRequest == device::rsp1b::kReqGpioExt &&
        (t.wValue >> 8) == device::rsp1b::hw::kExpGpioA &&
        !(t.wValue & device::rsp1b::hw::kRsp1bBiasTOff)) return result(false);
    const bool rxCommand = t.bmRequestType == 0x40 && t.wLength == 0;
    if (rxCommand && t.bRequest == device::rsp1a::kReqStart) rxMayBeRunning_ = true;
    const bool ok = transport_->control(t.bmRequestType, t.bRequest, t.wValue, t.wIndex,
        t.wLength ? t.data.data() : nullptr, t.wLength) == t.wLength;
    if (ok && rxCommand && t.bRequest == device::rsp1a::kReqStop) rxMayBeRunning_ = false;
    return result(ok);
}
int Probe::stream(device::rsp1b::StreamOp op) {
    using Op = device::rsp1b::StreamOp;
    try {
        if (op == Op::Uninit) { transport_->stop(); return 0; }
        if (cancelled() && !cleaning_) { protocolIoFailed_ = true; return 1; }
        if (op == Op::Init) {
            packets_->restart(pumpStarted_); pumpStarted_ = true;
            deliveryFlags_ |= Start;
            transport_->start(*packets_); return 0;
        }
        // USB port reset is deliberately unsupported on Android authorized fds.
        if (op == Op::ResetDevice) { protocolIoFailed_ = true; return 1; }
        // Protocol flush occurs after transfers stop. No stale packet is exposed.
        if (op == Op::Flush) { transport_->flush(cleaning_); return 0; }
    } catch (const std::exception& e) { error_ = e.what(); }
    protocolIoFailed_ = true; return 1;
}
int Probe::readFirstBlock(device::rsp1b::ToggleBits& t) {
    Packet p; unsigned count = 0;
    auto end = std::chrono::steady_clock::now() + std::chrono::seconds(2);
    while (count < 384 && !cancelled() && !transport_->gone() && std::chrono::steady_clock::now() < end) {
        if (packets_->popPacket(p)) { ++count; initialDiscarded_ += packets_->packetSamples(); }
        else sleepMs(1);
    }
    if (count != 384) { protocolIoFailed_ = true; error_ = "No complete startup packet sequence"; return 1; }
    const auto h = dsp::parsePacketHeader(p.bytes.data());
    t = {bool(h.grToggle), bool(h.rfToggle), bool(h.fsToggle)};
    startupGrToggle_ = t.gr;
    return 0;
}
void Probe::sleepMs(unsigned ms) {
    for (unsigned i = 0; i < ms && (cleaning_ || !cancelled()); ++i) std::this_thread::sleep_for(std::chrono::milliseconds(1));
}
void Probe::error(const device::rsp1b::ErrorRecord& r) { if (!r.logOnly) error_ = r.message.substr(0, 300); }
void Probe::uploadFirmware(int fd, Profile profile) {
    const auto id = openQualified(fd, profile);
    if (id.bcd != 0x0200) throw std::runtime_error("Firmware upload is allowed only in ROM-loader state");
    for (size_t off = 0; off < sizeof(firmwareImage); off += 4096) {
        checkCancel();
        auto n = uint16_t(std::min(size_t(4096), sizeof(firmwareImage) - off));
        if (transport_->control(0x40, 0x44, uint16_t(off), 0,
            const_cast<uint8_t*>(firmwareImage + off), n) != n) throw std::runtime_error("Volatile firmware transfer failed");
    }
    checkCancel();
    if (transport_->control(0x40, 0x41, 0x8008, 0, nullptr, 0) != 0)
        throw std::runtime_error("Firmware CPU hold failed");
    // The restart may disconnect before its response. Never try to reuse this grant.
    transport_->control(0x40, 0x40, 1, 0, nullptr, 0);
    close();
}
}
