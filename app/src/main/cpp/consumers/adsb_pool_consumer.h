// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once

#include "../pool/consumer.h"
#include "adsb_wide.h"
#include "output_signal.h"
#include "stream_boundary.h"
#include "../pool/iq_convert.h"
#include <array>
#include <memory>

namespace sdr {

struct AdsbPoolBatch {
    uint64_t epoch = 0;
    BlockMeta input;                 // acquisition interval, including zero-output blocks
    uint64_t origin = 0;             // original input index at FIR reset
    uint64_t scannerFirst = 0;       // segment-local on the 2/5 branch
    uint32_t scannerCount = 0;
    std::array<double, kMaxIqComplex> magnitudes;
};

struct AdsbPoolProgress {
    uint32_t generation;
    uint64_t through;  // exclusive, including discarded input
};

struct AdsbPoolStats {
    uint64_t batches, magnitudes, overflowBlocks, overflowComplex;
    uint64_t staleBlocks, staleComplex, rejectedBlocks, rejectedComplex;
    uint64_t gaps, unlocated, poolSkippedBlocks, knownMissingComplex, peakQueueBlocks, inputComplex;
};

class AdsbPoolConsumer final : public IqConsumer {
public:
    AdsbPoolConsumer(uint32_t rate, int64_t center, uint32_t queueBlocks);
    ConsumerSpec spec() const override {
        return {ConsumerSpec::Kind::Wide, 0, 0, 0, adsb_detail::kMinRate};
    }
    void process(const cf32* samples, const BlockMeta& meta) override;
    void gap(const IqGap& gap) override;
    void reconfigure(const BlockMeta& meta) override;

    OutputSignal& outputSignal() { return outputSignal_; }
    bool read(AdsbPoolBatch& out);
    // Owner calls only after successful detach and empty read, with its last copied batch.
    bool finishObserved(AdsbPoolBatch& last);
    uint64_t epoch() const { return continuity_.epoch(); }
    bool current(uint64_t epoch) const;
    std::optional<AdsbPoolProgress> progress() const;
    AdsbPoolStats stats() const;
    void retire();

private:
    void consume(const cf32* samples, const BlockMeta& meta);
    void resetAtNextInput();

    const uint32_t rate_;
    const int64_t center_;
    const uint32_t queueBlocks_;
    adsb_detail::Magnitude magnitude_;
    std::unique_ptr<adsb_detail::WideChannel> wide_;
    std::unique_ptr<AdsbPoolBatch[]> queue_;
    consumer_detail::Continuity continuity_;
    OutputSignal outputSignal_;
    bool needReset_ = true;
    uint64_t origin_ = 0;

    std::atomic<bool> retired_{false};
    std::atomic<uint64_t> read_{0}, write_{0};
    std::atomic<uint64_t> progressSequence_{0}, through_{0};
    std::atomic<uint32_t> generation_{0};
    std::atomic<uint64_t> peakQueue_{0}, inputComplex_{0};
    std::atomic<uint64_t> batches_{0}, magnitudes_{0}, missing_{0};
    std::atomic<uint64_t> overflow_{0}, overflowComplex_{0}, stale_{0}, staleComplex_{0};
    std::atomic<uint64_t> rejected_{0}, rejectedComplex_{0};
};

}  // namespace sdr
