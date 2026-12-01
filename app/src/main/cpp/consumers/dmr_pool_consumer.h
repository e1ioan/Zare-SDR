// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once

#include "../pool/consumer.h"
#include "stream_boundary.h"
#include "output_signal.h"
#include "dmr_iq_frontend.h"

namespace sdr {

struct DmrPoolBatch {
    uint64_t epoch = 0;
    BlockMeta input;
    uint64_t origin = 0;
    zare::DmrDiscriminatorBlock audio;
};

struct DmrPoolProgress {
    uint32_t generation;
    uint64_t through; // exclusive, including explicitly discarded inputs
};

struct DmrPoolStats {
    uint64_t publishedBlocks, publishedPcm;
    uint64_t overflowBlocks, overflowComplex;
    uint64_t staleBlocks, staleComplex;
    uint64_t rejectedBlocks, rejectedComplex;
    uint64_t gapCount, unlocatedGaps, poolSkippedBlocks, knownMissingComplex;
};

class DmrPoolConsumer final : public IqConsumer {
public:
    DmrPoolConsumer(zare::DmrIqSource plan, uint32_t queueBlocks);
    ConsumerSpec spec() const override { return {}; }
    void process(const cf32* samples, const BlockMeta& meta) override;
    void gap(const IqGap& gap) override;
    void reconfigure(const BlockMeta& meta) override;

    // One reader, independent of the pool's worker. No lease crosses this boundary.
    OutputSignal& outputSignal() { return outputSignal_; }
    bool read(DmrPoolBatch& out);
    bool current(uint64_t epoch) const;
    uint64_t epoch() const { return continuity_.epoch(); }
    std::optional<DmrPoolProgress> progress() const;
    DmrPoolStats stats() const;
    void retire() {
        retired_.store(true, std::memory_order_release);
        outputSignal_.notify();
    }

private:
    OutputSignal outputSignal_;
    void consume(const cf32* samples, const BlockMeta& meta);
    void resetAtNextInput();

    const zare::DmrIqSource plan_;
    zare::DmrIqFrontend frontend_;
    const uint32_t queueBlocks_;
    std::unique_ptr<DmrPoolBatch[]> queue_;
    consumer_detail::Continuity continuity_;
    bool needReset_ = true;
    uint64_t origin_ = 0;

    std::atomic<bool> retired_{false};
    std::atomic<uint64_t> read_{0}, write_{0};
    std::atomic<uint64_t> progressSequence_{0}, through_{0};
    std::atomic<uint32_t> generation_{0};
    std::atomic<uint64_t> published_{0}, pcm_{0}, missing_{0};
    std::atomic<uint64_t> overflow_{0}, overflowComplex_{0}, stale_{0}, staleComplex_{0};
    std::atomic<uint64_t> rejected_{0}, rejectedComplex_{0};
};

} // namespace sdr
