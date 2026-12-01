// SPDX-License-Identifier: GPL-3.0-or-later
#include "ais_pool_consumer.h"

#include "../pool/iq_pool.h"
#include <stdexcept>

namespace sdr {
namespace {
uint32_t checkedQueueSize(uint32_t rate, int64_t center, uint32_t count) {
    if (!ais_detail::acceptsPool(rate, center))
        throw std::invalid_argument("Unsupported AIS pool rate or center");
    if (!count || count > IqPool::Config::kMaxSlots)
        throw std::invalid_argument("Invalid AIS pool queue size");
    return count;
}
}

AisPoolConsumer::AisPoolConsumer(uint32_t rate, int64_t center, uint32_t queueBlocks)
    : rate_(rate), center_(center), queueBlocks_(checkedQueueSize(rate, center, queueBlocks)),
      bank_(rate, center), queue_(std::make_unique<AisPoolBatch[]>(queueBlocks_)) {}

void AisPoolConsumer::gap(const IqGap& gap) {
    continuity_.gap(gap);
    if (gap.missing)
        missing_.fetch_add(gap.missing->end - gap.missing->first, std::memory_order_relaxed);
    needReset_ = true;
    outputSignal_.notify();
}

void AisPoolConsumer::reconfigure(const BlockMeta& meta) {
    continuity_.reconfigure(meta);
    needReset_ = true;
    outputSignal_.notify();
}

void AisPoolConsumer::resetAtNextInput() {
    if (!needReset_) continuity_.advance();
    needReset_ = true;
}

void AisPoolConsumer::process(const cf32* samples, const BlockMeta& meta) {
    if (retired_.load(std::memory_order_acquire)) return;
    consume(samples, meta);
    // Bracket the generation and exclusive index with the same SC sequence.
    progressSequence_.fetch_add(1);
    generation_.store(meta.generation);
    through_.store(meta.first + meta.count);
    progressSequence_.fetch_add(1);
    outputSignal_.notify();
}

void AisPoolConsumer::consume(const cf32* samples, const BlockMeta& meta) {
    if (meta.sampleRate != rate_ || meta.count > input_rates::blockLimit(rate_) || meta.centerHz != center_ ||
        !meta.count || meta.count > ais_detail::kMaxComplex ||
        meta.first > uint64_t(INT64_MAX) / 2 - meta.count) {
        rejected_.fetch_add(1, std::memory_order_relaxed);
        rejectedComplex_.fetch_add(meta.count, std::memory_order_relaxed);
        resetAtNextInput();
        return;
    }
    const auto pos = write_.load(std::memory_order_relaxed);
    if (pos - read_.load(std::memory_order_acquire) == queueBlocks_) {
        overflow_.fetch_add(1, std::memory_order_relaxed);
        overflowComplex_.fetch_add(meta.count, std::memory_order_relaxed);
        resetAtNextInput();
        return;
    }

    if (needReset_) {
        bank_.reset();
        needReset_ = false;
    }
    bank_.beginBlock(meta.first);
    for (uint32_t n = 0; n < meta.count; ++n)
        bank_.push(samples[n].real(), samples[n].imag(), n);

    auto& batch = queue_[pos % queueBlocks_];
    batch.epoch = epoch();
    batch.input = meta;
    const auto& a = bank_.channels[0];
    const auto& b = bank_.channels[1];
    if(a.recovery.overflow || b.recovery.overflow) {
        overflow_.fetch_add(1,std::memory_order_relaxed);
        overflowComplex_.fetch_add(meta.count,std::memory_order_relaxed);
        resetAtNextInput();return;
    }
    ais_detail::encodeRecovery(bank_.channels,batch.recovered.data());
    batch.levelCount = a.count;
    std::copy_n(a.levels.begin(), a.count, batch.levelsA.begin());
    std::copy_n(b.levels.begin(), a.count, batch.levelsB.begin());
    std::copy_n(a.offsets.begin(), a.count, batch.offsetsComplex.begin());
    batches_.fetch_add(1, std::memory_order_relaxed);
    levels_.fetch_add(a.count, std::memory_order_relaxed);
    write_.store(pos + 1, std::memory_order_release);
    continuity_.published();
}

void AisPoolConsumer::retire() {
    retired_.store(true, std::memory_order_release);
    outputSignal_.notify();
}

bool AisPoolConsumer::current(uint64_t requested) const {
    return requested && !retired_.load(std::memory_order_acquire) && requested == epoch();
}

bool AisPoolConsumer::read(AisPoolBatch& out) {
    auto pos = read_.load(std::memory_order_relaxed);
    const auto end = write_.load(std::memory_order_acquire);
    while (pos != end) {
        const auto& batch = queue_[pos % queueBlocks_];
        const auto batchEpoch = batch.epoch;
        const auto count = batch.input.count;
        const bool copied = current(batchEpoch);
        if (copied) out = batch;
        read_.store(++pos, std::memory_order_release);
        if (copied && current(batchEpoch)) return true;
        stale_.fetch_add(1, std::memory_order_relaxed);
        staleComplex_.fetch_add(count, std::memory_order_relaxed);
    }
    return false;
}

std::optional<AisPoolProgress> AisPoolConsumer::progress() const {
    const auto sequence = progressSequence_.load();
    if (!sequence || sequence % 2) return {};
    const AisPoolProgress progress{generation_.load(), through_.load()};
    if (progressSequence_.load() != sequence) return {};
    return progress;
}

AisPoolStats AisPoolConsumer::stats() const {
    return {batches_.load(), levels_.load(), overflow_.load(), overflowComplex_.load(),
            stale_.load(), staleComplex_.load(), rejected_.load(), rejectedComplex_.load(),
            continuity_.gaps(), continuity_.unlocated(), continuity_.skipped(), missing_.load()};
}
}  // namespace sdr

void sdr::AisPoolConsumer::finishRecovery(uint8_t* output) {
    bank_.finishRecovery();ais_detail::encodeRecovery(bank_.channels,output);
}
