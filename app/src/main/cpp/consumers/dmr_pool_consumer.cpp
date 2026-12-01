// SPDX-License-Identifier: GPL-3.0-or-later
#include "dmr_pool_consumer.h"

#include "../pool/iq_pool.h"
#include <stdexcept>
#include <utility>

namespace sdr {
namespace {
uint32_t checkedQueueSize(uint32_t count) {
    if (!count || count > IqPool::Config::kMaxSlots)
        throw std::invalid_argument("Invalid DMR pool queue size");
    return count;
}
}

DmrPoolConsumer::DmrPoolConsumer(zare::DmrIqSource plan, uint32_t queueBlocks)
    : plan_(std::move(plan)), frontend_(plan_), queueBlocks_(checkedQueueSize(queueBlocks)),
      queue_(std::make_unique<DmrPoolBatch[]>(queueBlocks_)) {}

void DmrPoolConsumer::gap(const IqGap& gap) {
    continuity_.gap(gap);
    if (gap.missing)
        missing_.fetch_add(gap.missing->end - gap.missing->first, std::memory_order_relaxed);
    needReset_ = true;
}

void DmrPoolConsumer::reconfigure(const BlockMeta& meta) {
    continuity_.reconfigure(meta);
    needReset_ = true;
}

void DmrPoolConsumer::resetAtNextInput() {
    if (!needReset_) continuity_.advance();
    needReset_ = true;
}

void DmrPoolConsumer::process(const cf32* samples, const BlockMeta& meta) {
    if (retired_.load(std::memory_order_acquire)) return;
    consume(samples, meta);
    // SC sequence brackets the generation/index pair for the independent reader.
    progressSequence_.fetch_add(1);
    generation_.store(meta.generation);
    through_.store(meta.first + meta.count);
    progressSequence_.fetch_add(1);
    outputSignal_.notify();
}

void DmrPoolConsumer::consume(const cf32* samples, const BlockMeta& meta) {
    if (meta.sampleRate != uint32_t(plan_.sampleRate) || meta.centerHz != plan_.centerHz ||
        !meta.count || meta.count > zare::DmrIqFrontend::MaxComplex ||
        meta.first > uint64_t(INT64_MAX) - meta.count) {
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
        origin_ = meta.first;
        frontend_.reset(origin_);
        needReset_ = false;
    }
    auto& batch = queue_[pos % queueBlocks_];
    batch.epoch = continuity_.epoch();
    batch.input = meta;
    batch.origin = origin_;
    batch.audio = frontend_.processCf32(samples, meta.count, meta.first);
    published_.fetch_add(1, std::memory_order_relaxed);
    pcm_.fetch_add(batch.audio.count, std::memory_order_relaxed);
    write_.store(pos + 1, std::memory_order_release);
    continuity_.published();
}

bool DmrPoolConsumer::current(uint64_t epoch) const {
    return epoch && !retired_.load(std::memory_order_acquire) && epoch == continuity_.epoch();
}

bool DmrPoolConsumer::read(DmrPoolBatch& out) {
    auto pos = read_.load(std::memory_order_relaxed);
    const auto end = write_.load(std::memory_order_acquire);
    while (pos != end) {
        const auto& batch = queue_[pos % queueBlocks_];
        const auto epoch = batch.epoch;
        const auto count = batch.input.count;
        const bool copied = current(epoch);
        if (copied) out = batch;
        read_.store(++pos, std::memory_order_release);
        if (copied && current(epoch)) return true;
        stale_.fetch_add(1, std::memory_order_relaxed);
        staleComplex_.fetch_add(count, std::memory_order_relaxed);
    }
    return false;
}

std::optional<DmrPoolProgress> DmrPoolConsumer::progress() const {
    const auto sequence = progressSequence_.load();
    if (!sequence || sequence % 2) return {};
    const DmrPoolProgress progress{generation_.load(), through_.load()};
    if (progressSequence_.load() != sequence) return {};
    return progress;
}

DmrPoolStats DmrPoolConsumer::stats() const {
    return {published_.load(), pcm_.load(), overflow_.load(), overflowComplex_.load(),
            stale_.load(), staleComplex_.load(), rejected_.load(), rejectedComplex_.load(),
            continuity_.gaps(), continuity_.unlocated(), continuity_.skipped(), missing_.load()};
}
} // namespace sdr
