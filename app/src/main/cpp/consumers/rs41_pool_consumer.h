// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once

#include "../pool/consumer.h"
#include "rs41_discriminator.h"
#include "output_signal.h"
#include "stream_boundary.h"
#include <array>
#include <memory>

namespace sdr {

struct Rs41PoolBatch {
    uint64_t epoch = 0;
    BlockMeta input;
    int discriminatorCount = 0;
    std::array<double, rs41_detail::kMaxDiscriminator> samples{};
    std::array<int32_t, rs41_detail::kMaxDiscriminator> offsetsComplex{};
};

struct Rs41PoolProgress {
    uint32_t generation;
    uint64_t through;  // exclusive, including discarded input
};

struct Rs41PoolStats {
    uint64_t batches, discriminatorSamples, overflowBlocks, overflowComplex;
    uint64_t staleBlocks, staleComplex, rejectedBlocks, rejectedComplex;
    uint64_t gaps, unlocated, poolSkippedBlocks, knownMissingComplex;
};

class Rs41PoolConsumer final : public IqConsumer {
public:
    Rs41PoolConsumer(uint32_t rate, int64_t center, uint32_t queueBlocks);
    ConsumerSpec spec() const override { return {}; }
    void process(const cf32* samples, const BlockMeta& meta) override;
    void gap(const IqGap& gap) override;
    void reconfigure(const BlockMeta& meta) override;

    OutputSignal& outputSignal() { return outputSignal_; }
    bool read(Rs41PoolBatch& out);
    uint64_t epoch() const { return continuity_.epoch(); }
    bool current(uint64_t epoch) const;
    std::optional<Rs41PoolProgress> progress() const;
    Rs41PoolStats stats() const;
    void retire();

private:
    void consume(const cf32* samples, const BlockMeta& meta);
    void resetAtNextInput();

    const uint32_t rate_;
    const int64_t center_;
    const uint32_t queueBlocks_;
    rs41_detail::Discriminator discriminator_;
    std::unique_ptr<Rs41PoolBatch[]> queue_;
    consumer_detail::Continuity continuity_;
    OutputSignal outputSignal_;
    bool needReset_ = true;

    std::atomic<bool> retired_{false};
    std::atomic<uint64_t> read_{0}, write_{0};
    std::atomic<uint64_t> progressSequence_{0}, through_{0};
    std::atomic<uint32_t> generation_{0};
    std::atomic<uint64_t> batches_{0}, discriminatorSamples_{0}, missing_{0};
    std::atomic<uint64_t> overflow_{0}, overflowComplex_{0}, stale_{0}, staleComplex_{0};
    std::atomic<uint64_t> rejected_{0}, rejectedComplex_{0};
};

}  // namespace sdr
