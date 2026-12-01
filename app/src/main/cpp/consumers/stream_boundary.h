#pragma once

#include "../pool/iq_types.h"
#include <atomic>

namespace sdr {

struct StreamBoundary {
    uint64_t epoch = 0;
    std::optional<IqGap> gap;
    uint64_t gapCount = 0;
    uint64_t unlocatedGapCount = 0;
};

namespace consumer_detail {

// Worker owns the stamp. Readers only check the atomic epoch and their copy.
class Continuity {
    StreamBoundary boundary_;
    bool configured_ = false;
    bool unpublishedGap_ = false;
    std::atomic<uint64_t> epoch_{0};
    std::atomic<uint64_t> gaps_{0}, unlocated_{0}, skipped_{0};

    void record(const IqGap& gap) {
        const bool earlierUnknown = unpublishedGap_ && boundary_.gap->unlocated;
        boundary_.gap = gap;
        boundary_.gap->unlocated |= earlierUnknown;
        unpublishedGap_ = true;
        gaps_.store(++boundary_.gapCount, std::memory_order_relaxed);
        if (gap.unlocated) {
            unlocated_.store(++boundary_.unlocatedGapCount, std::memory_order_relaxed);
        }
        skipped_.fetch_add(gap.skippedBlocks, std::memory_order_relaxed);
    }

public:
    void advance() {
        epoch_.store(++boundary_.epoch, std::memory_order_release);
    }
    void gap(const IqGap& gap) {
        record(gap);
        advance();
    }
    void reconfigure(const BlockMeta& meta) {
        if (!unpublishedGap_) {
            boundary_.gap.reset();
            if (!configured_ && meta.discontinuity) {
                record({meta.generation, meta.generation, {}, 0, {}, {}, true});
            }
        }
        configured_ = true;
        advance();
    }
    void published() { unpublishedGap_ = false; }
    const StreamBoundary& stamp() const { return boundary_; }
    uint64_t epoch() const { return epoch_.load(std::memory_order_acquire); }
    uint64_t gaps() const { return gaps_.load(std::memory_order_relaxed); }
    uint64_t unlocated() const { return unlocated_.load(std::memory_order_relaxed); }
    uint64_t skipped() const { return skipped_.load(std::memory_order_relaxed); }
};

}  // namespace consumer_detail
}  // namespace sdr
