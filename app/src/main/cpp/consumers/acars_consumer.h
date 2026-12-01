#pragma once

#include "../acars_channel_bank.h"
#include "../pool/consumer.h"
#include "stream_boundary.h"
#include "output_signal.h"

#include <memory>
#include <string>

namespace sdr {

struct AcarsPoolPlan {
    std::string id;
    std::array<int64_t, acars_detail::kMaxChannels> channelsHz{};
    uint32_t count = 0;
};

struct AcarsPoolPcm {
    StreamBoundary boundary;
    BlockMeta input;
    uint64_t origin = 0;   // original complex index where the channel bank reset
    uint64_t firstPcm = 0; // 64 kHz index relative to origin
    uint32_t count = 0;   // PCM samples per channel, in plan order
    std::array<std::array<float, acars_detail::kMaxPcm>, acars_detail::kMaxChannels> channels;
};

struct AcarsPoolProgress {
    uint32_t generation;
    uint64_t sourceThrough; // exclusive, including input explicitly discarded
};

struct AcarsPoolStats {
    uint64_t publishedBatches, publishedPcmPerChannel;
    uint64_t outputDroppedBlocks, outputDroppedComplex;
    uint64_t staleBatches, rejectedInputBlocks;
    uint64_t poolSkippedBlocks, gaps, unlocatedGaps;
};

class AcarsPoolConsumer final : public IqConsumer {
public:
    // Construct/attach on the control owner. Replace the instance to change plans.
    explicit AcarsPoolConsumer(AcarsPoolPlan plan, uint32_t queueBlocks, uint32_t sourceRate = 0);
    ~AcarsPoolConsumer() override;
    ConsumerSpec spec() const override;
    void process(const cf32* samples, const BlockMeta& meta) override;
    void gap(const IqGap& gap) override;
    void reconfigure(const BlockMeta& meta) override;

    const AcarsPoolPlan& plan() const;
    // Single modem reader. Output is caller-owned. Recheck isCurrent before
    // accepting decoded results, under Main's source/control publication gate.
    bool read(AcarsPoolPcm& out);
    bool isCurrent(uint64_t epoch) const;
    AcarsPoolStats stats() const;
    // Concurrent nonblocking EOF fence. Empty until the first block or if busy.
    std::optional<AcarsPoolProgress> progress() const;
    // Control owner. Invalidate before detach on cancellation. At natural EOF,
    // detach after all input is processed, then drain before retiring.
    void retire();
    OutputSignal& outputSignal();

private:
    struct Impl;
    std::unique_ptr<Impl> impl_;
};

}  // namespace sdr
