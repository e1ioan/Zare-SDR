// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once

#include "../pool/consumer.h"
#include "ism_envelope.h"
#include "ism_fsk.h"
#include "output_signal.h"
#include "stream_boundary.h"
#include <memory>

namespace sdr {

struct IsmPoolBatch {
    uint64_t epoch = 0;
    BlockMeta input;
    ism_detail::PulseBatch pulses;
    ism_detail::FskBatch fsk;
};

struct IsmPoolProgress {
    uint32_t generation;
    uint64_t through;  // exclusive, including discarded input
};

struct IsmPoolStats {
    uint64_t batches, pulseEvents, overflowBlocks, overflowComplex;
    uint64_t staleBlocks, staleComplex, rejectedBlocks, rejectedComplex;
    uint64_t gaps, unlocated, poolSkippedBlocks, knownMissingComplex;
};

class IsmPoolConsumer final : public IqConsumer {
public:
    IsmPoolConsumer(uint32_t rate, int64_t center, uint32_t queueBlocks, int usableBandwidth = 0);
    ConsumerSpec spec() const override { return {}; }
    void process(const cf32* samples, const BlockMeta& meta) override;
    void gap(const IqGap& gap) override;
    void reconfigure(const BlockMeta& meta) override;

    OutputSignal& outputSignal() { return outputSignal_; }
    bool read(IsmPoolBatch& out);
    uint64_t epoch() const { return continuity_.epoch(); }
    bool current(uint64_t epoch) const;
    std::optional<IsmPoolProgress> progress() const;
    IsmPoolStats stats() const;
    void retire();

private:
    void consume(const cf32* samples, const BlockMeta& meta);
    void resetAtNextInput();

    const uint32_t rate_;
    const int64_t center_;
    const uint32_t queueBlocks_;
    ism_detail::Envelope envelope_;
    ism_detail::FskBank fsk_;
    std::unique_ptr<IsmPoolBatch[]> queue_;
    consumer_detail::Continuity continuity_;
    OutputSignal outputSignal_;
    bool needReset_ = true;

    std::atomic<bool> retired_{false};
    std::atomic<uint64_t> read_{0}, write_{0};
    std::atomic<uint64_t> progressSequence_{0}, through_{0};
    std::atomic<uint32_t> generation_{0};
    std::atomic<uint64_t> batches_{0}, pulseEvents_{0}, missing_{0};
    std::atomic<uint64_t> overflow_{0}, overflowComplex_{0}, stale_{0}, staleComplex_{0};
    std::atomic<uint64_t> rejected_{0}, rejectedComplex_{0};
};

}  // namespace sdr
