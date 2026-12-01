#pragma once

#include "../pool/consumer.h"
#include "stream_boundary.h"
#include <array>
#include <memory>

namespace sdr {

inline constexpr uint32_t kAmPcmRate = 64000;
inline constexpr uint32_t kAmPcmMax = 1024;
inline constexpr uint32_t kAmQueueBlocks = 8;

struct AmSettings {
    double offsetHz = 0;
    uint32_t bandwidthHz = 10000;
    bool agc = true;
    float squelchDbfs = -120;
};

struct AmPcmBlock {
    uint32_t generation = 0;
    int64_t centerHz = 0;
    uint32_t sourceRate = 0;
    uint64_t revision = 0;
    StreamBoundary boundary;
    uint64_t sourceAnchor = 0;
    uint64_t firstPcm = 0;
    uint64_t sourceThrough = 0;
    uint32_t count = 0;
    float levelDbfs = -140;
    bool squelchOpen = false;
    std::array<float, kAmPcmMax> raw{};
    std::array<float, kAmPcmMax> playback{};
};

struct AmConsumerStats {
    uint64_t blocksQueued;
    uint64_t pcmProduced;
    uint64_t outputDroppedBlocks;
    uint64_t outputDroppedPcm;
    uint64_t staleOutputBlocks;
    uint64_t unconfiguredInputBlocks;
    uint64_t unsupportedRateBlocks;
    uint64_t outOfSpanBlocks;
    uint64_t poolSkippedBlocks;
    uint64_t gaps;
    uint64_t unlocatedGaps;
};

class VfoConsumer;

class AmConsumer final : public IqConsumer {
public:
    // initialChannelHz describes the initial pool registration. Configure
    // offsets are relative to the source center of their named generation.
    AmConsumer(int64_t initialChannelHz, uint32_t generation, AmSettings settings = {});
    AmConsumer(int64_t initialChannelHz, uint32_t generation, AmSettings settings,
               uint32_t pcmQueueBlocks);
    ~AmConsumer() override;
    ConsumerSpec spec() const override;
    void process(const cf32* samples, const BlockMeta& meta) override;
    void gap(const IqGap& gap) override;
    void reconfigure(const BlockMeta& meta) override;

    // Control owner only. Initial settings have revision 1; 0 means rejected.
    uint64_t configure(uint32_t generation, AmSettings settings);
    // Single nonblocking reader. Discards stale epochs, generations and
    // settings older than minRevision. Caller owns the copied output.
    bool read(uint32_t generation, uint64_t minRevision, AmPcmBlock& out);
    uint64_t epoch() const;
    AmConsumerStats stats() const;

private:
    std::unique_ptr<VfoConsumer> vfo_;
};

}  // namespace sdr
