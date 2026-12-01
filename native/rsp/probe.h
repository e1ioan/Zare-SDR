// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once
#include "acquisition_modes.h"
#include "packet_stream.h"
#include "auto_if.h"
#include "preview.h"
#include "core/device/rsp1a/Rsp1aProtocol.h"
#include "core/device/DefaultParams.h"
#include <atomic>
#include <memory>
#include <string>
#include <thread>
#include <variant>

namespace zare::rsp {
struct Config {
    int rate = 2000000;
    int64_t hz = 100000000;
    int lna = 3, ifReduction = 50;
    bool autoIf = false;
    void validate(Profile profile) const;
    void validateFm(bool biasT) const;
    bool operator==(const Config& other) const {
        return rate == other.rate && hz == other.hz &&
            lna == other.lna && ifReduction == other.ifReduction && autoIf == other.autoIf;
    }
};
struct Identity { uint16_t vid = 0, pid = 0, bcd = 0; bool bulk81Alt3 = false; };
class Transport {
public:
    virtual ~Transport() = default;
    virtual Identity open(int fd) = 0;
    virtual int control(uint8_t type, uint8_t req, uint16_t value, uint16_t index,
                        uint8_t* data, uint16_t size) = 0;
    virtual int alternate(int setting) = 0;
    virtual void start(PacketStream& sink) = 0;
    virtual void flush(bool cleanup) = 0;
    virtual void stop() = 0; // drain all completion callbacks before returning
    virtual bool gone() const = 0;
    virtual uint64_t errors() const = 0;
    virtual void close() = 0;
};
std::unique_ptr<Transport> usbTransport(std::atomic<bool>& cancel);
class Probe final : private sdrplay::device::rsp1b::Io {
public:
    Probe();
    explicit Probe(std::unique_ptr<Transport> transport);
    ~Probe();
    Probe(const Probe&) = delete;
    Probe& operator=(const Probe&) = delete;
    // All except cancel() are acquisition-owner-thread only. Never join from UI.
    void open(int fd, Profile profile, Config config);
    void openFm(int fd, Profile profile, Config config, bool biasT);
    void uploadFirmware(int fd, Profile profile); // compiled-from-source RAM image; then regrant
    bool read(Block& block);
    void configure(Config config); // explicit stop/restart; unknown gap, no fake continuity
    void cancel() { cancelled_.store(true); }
    void close(); // idempotent, owner cleanup only
    PacketStats stats() const { return packets_->stats(); }
    uint64_t transferErrors() const { return transport_->errors(); }
    uint64_t initialDiscarded() const { return initialDiscarded_; }
    uint64_t ownerProcessingNs() const { return ownerProcessingNs_; }
    Preview& preview() { checkOwner(); checkCancel(); return preview_; }
    uint64_t startupCounterGaps() const { return startupCounterGaps_; }
    Config config() const { return config_; }
    Profile profile() const { return profile_; }
    int tunerBandwidthHz() const { return tunerBandwidthHz_; }
    const AutoIf& autoIf() const { return autoIf_; }
    bool cancelled() const { return cancelled_.load(); }
private:
    int control(sdrplay::device::rsp1b::ControlTransfer& t) override;
    int stream(sdrplay::device::rsp1b::StreamOp op) override;
    int readFirstBlock(sdrplay::device::rsp1b::ToggleBits& t) override;
    void sleepMs(unsigned ms) override;
    void error(const sdrplay::device::rsp1b::ErrorRecord& r) override;
    void armed(sdrplay::device::rsp1b::Change c, bool toggle, bool report) override;
    void updateAutoIf(const Block& block);
    void checkCancel() const;
    void controlStop();
    void openStream(int fd, Profile profile, const Config& config);
    void startProtocol(const Config& config);
    void checkOwner() const;
    Identity openQualified(int fd, Profile profile);
    std::atomic<bool> cancelled_{false};
    int tunerBandwidthHz_ = 0;
    std::unique_ptr<Transport> transport_;
    std::unique_ptr<PacketStream> packets_{new PacketStream};
    sdrplay::ipc::CmdMap params_{};
    using ProtocolA = sdrplay::device::rsp1a::Protocol;
    using ProtocolB = sdrplay::device::rsp1b::Protocol;
    std::variant<std::unique_ptr<ProtocolA>, std::unique_ptr<ProtocolB>> protocol_;
    Profile profile_ = Profile::Unidentified;
    std::thread::id owner_{};
    bool pumpStarted_ = false;
    uint32_t deliveryFlags_ = Start;
    bool opened_ = false, terminal_ = false, cleaning_ = false;
    bool protocolIoFailed_ = false;
    bool protocolStarted_ = false, rxMayBeRunning_ = false;
    bool fmOnly_ = false;
    Config config_{};
    AutoIf autoIf_;
    bool startupGrToggle_ = false, armedGrToggle_ = false, grArmed_ = false;
    uint64_t initialDiscarded_ = 0, ownerProcessingNs_ = 0;
    std::string error_;
    Preview preview_;
    uint64_t startupCounterGaps_ = 0;
};
}
