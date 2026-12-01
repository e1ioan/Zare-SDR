// SPDX-License-Identifier: GPL-3.0-or-later
#include "rs41_pool_consumer.h"

#include "../pool/iq_pool.h"
#include <stdexcept>

namespace sdr {
namespace {
uint32_t checkedQueueSize(uint32_t rate, int64_t center, uint32_t count) {
    if (!rs41_detail::acceptsPool(rate, center))
        throw std::invalid_argument("Unsupported RS41 pool rate or center");
    if (!count || count > IqPool::Config::kMaxSlots)
        throw std::invalid_argument("Invalid RS41 pool queue size");
    return count;
}
}

Rs41PoolConsumer::Rs41PoolConsumer(uint32_t rate, int64_t center, uint32_t queueBlocks)
    : rate_(rate), center_(center), queueBlocks_(checkedQueueSize(rate, center, queueBlocks)),
      discriminator_(rate), queue_(std::make_unique<Rs41PoolBatch[]>(queueBlocks_)) {}

void Rs41PoolConsumer::gap(const IqGap& gap) {
    continuity_.gap(gap);
    if (gap.missing)
        missing_.fetch_add(gap.missing->end - gap.missing->first, std::memory_order_relaxed);
    needReset_ = true;
    outputSignal_.notify();
}

void Rs41PoolConsumer::reconfigure(const BlockMeta& meta) {
    continuity_.reconfigure(meta);
    needReset_ = true;
    outputSignal_.notify();
}

void Rs41PoolConsumer::resetAtNextInput() {
    if (!needReset_) continuity_.advance();
    needReset_ = true;
}

void Rs41PoolConsumer::process(const cf32* samples, const BlockMeta& meta) {
    if (retired_.load(std::memory_order_acquire)) return;
    consume(samples, meta);
    // Bracket the generation and exclusive index with the same SC sequence.
    progressSequence_.fetch_add(1);
    generation_.store(meta.generation);
    through_.store(meta.first + meta.count);
    progressSequence_.fetch_add(1);
    outputSignal_.notify();
}

void Rs41PoolConsumer::consume(const cf32* samples, const BlockMeta& meta) {
    if (meta.sampleRate != rate_ || meta.count > input_rates::blockLimit(rate_) || meta.centerHz != center_ ||
        !meta.count || meta.count > rs41_detail::kMaxComplex ||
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
        discriminator_.reset();
        needReset_ = false;
    }
    auto& batch = queue_[pos % queueBlocks_];
    batch.epoch = epoch();
    batch.input = meta;
    batch.discriminatorCount = 0;
    for (uint32_t n = 0; n < meta.count; ++n) {
        double value;
        if (discriminator_.push(samples[n].real(), samples[n].imag(), value)) {
            const int at = batch.discriminatorCount++;
            batch.samples[at] = value;
            batch.offsetsComplex[at] = n;
        }
    }
    batches_.fetch_add(1, std::memory_order_relaxed);
    discriminatorSamples_.fetch_add(batch.discriminatorCount, std::memory_order_relaxed);
    write_.store(pos + 1, std::memory_order_release);
    continuity_.published();
}

void Rs41PoolConsumer::retire() {
    retired_.store(true, std::memory_order_release);
    outputSignal_.notify();
}

bool Rs41PoolConsumer::current(uint64_t requested) const {
    return requested && !retired_.load(std::memory_order_acquire) && requested == epoch();
}

bool Rs41PoolConsumer::read(Rs41PoolBatch& out) {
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

std::optional<Rs41PoolProgress> Rs41PoolConsumer::progress() const {
    const auto sequence = progressSequence_.load();
    if (!sequence || sequence % 2) return {};
    const Rs41PoolProgress progress{generation_.load(), through_.load()};
    if (progressSequence_.load() != sequence) return {};
    return progress;
}

Rs41PoolStats Rs41PoolConsumer::stats() const {
    return {batches_.load(), discriminatorSamples_.load(), overflow_.load(), overflowComplex_.load(),
            stale_.load(), staleComplex_.load(), rejected_.load(), rejectedComplex_.load(),
            continuity_.gaps(), continuity_.unlocated(), continuity_.skipped(), missing_.load()};
}
}  // namespace sdr
