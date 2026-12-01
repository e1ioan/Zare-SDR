// SPDX-License-Identifier: GPL-3.0-or-later
#include "ism_pool_consumer.h"

#include "../pool/iq_pool.h"
#include <stdexcept>

namespace sdr {
namespace {
uint32_t checkedQueueSize(uint32_t rate, int64_t center, uint32_t count) {
    if (!ism_detail::acceptsPool(rate, center))
        throw std::invalid_argument("Unsupported ISM pool rate or center");
    if (!count || count > IqPool::Config::kMaxSlots)
        throw std::invalid_argument("Invalid ISM pool queue size");
    return count;
}
}

IsmPoolConsumer::IsmPoolConsumer(uint32_t rate, int64_t center, uint32_t queueBlocks, int usableBandwidth)
    : rate_(rate), center_(center), queueBlocks_(checkedQueueSize(rate, center, queueBlocks)),
      envelope_(rate), fsk_(rate, center, usableBandwidth > 0 ? usableBandwidth : int(rate)),
      queue_(std::make_unique<IsmPoolBatch[]>(queueBlocks_)) {}

void IsmPoolConsumer::gap(const IqGap& gap) {
    continuity_.gap(gap);
    if (gap.missing)
        missing_.fetch_add(gap.missing->end - gap.missing->first, std::memory_order_relaxed);
    needReset_ = true;
    outputSignal_.notify();
}

void IsmPoolConsumer::reconfigure(const BlockMeta& meta) {
    continuity_.reconfigure(meta);
    needReset_ = true;
    outputSignal_.notify();
}

void IsmPoolConsumer::resetAtNextInput() {
    if (!needReset_) continuity_.advance();
    needReset_ = true;
}

void IsmPoolConsumer::process(const cf32* samples, const BlockMeta& meta) {
    if (retired_.load(std::memory_order_acquire)) return;
    consume(samples, meta);
    // Bracket the generation and exclusive index with the same SC sequence.
    progressSequence_.fetch_add(1);
    generation_.store(meta.generation);
    through_.store(meta.first + meta.count);
    progressSequence_.fetch_add(1);
    outputSignal_.notify();
}

void IsmPoolConsumer::consume(const cf32* samples, const BlockMeta& meta) {
    if (meta.sampleRate != rate_ || meta.count > input_rates::blockLimit(rate_) || meta.centerHz != center_ ||
        !meta.count || meta.count > ism_detail::kMaxComplex ||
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
        envelope_.reset(meta.first);
        fsk_.reset();
        needReset_ = false;
    }
    auto& batch = queue_[pos % queueBlocks_];
    batch.epoch = epoch();
    batch.input = meta;
    batch.pulses.count = 0;
    fsk_.begin(batch.fsk);
    for (uint32_t n = 0; n < meta.count; ++n) {
        envelope_.push(samples[n].real(), samples[n].imag(), meta.first + n, n, batch.pulses);
        fsk_.push(samples[n], n, batch.fsk);
    }
    batches_.fetch_add(1, std::memory_order_relaxed);
    pulseEvents_.fetch_add(batch.pulses.count, std::memory_order_relaxed);
    write_.store(pos + 1, std::memory_order_release);
    continuity_.published();
}

void IsmPoolConsumer::retire() {
    retired_.store(true, std::memory_order_release);
    outputSignal_.notify();
}

bool IsmPoolConsumer::current(uint64_t requested) const {
    return requested && !retired_.load(std::memory_order_acquire) && requested == epoch();
}

bool IsmPoolConsumer::read(IsmPoolBatch& out) {
    auto pos = read_.load(std::memory_order_relaxed);
    const auto end = write_.load(std::memory_order_acquire);
    while (pos != end) {
        const auto& batch = queue_[pos % queueBlocks_];
        const auto batchEpoch = batch.epoch;
        const auto count = batch.input.count;
        const bool copied = current(batchEpoch);
        if (copied) {
            out.epoch = batchEpoch;
            out.input = batch.input;
            batch.pulses.copyTo(out.pulses);
            batch.fsk.copyTo(out.fsk);
        }
        read_.store(++pos, std::memory_order_release);
        if (copied && current(batchEpoch)) return true;
        stale_.fetch_add(1, std::memory_order_relaxed);
        staleComplex_.fetch_add(count, std::memory_order_relaxed);
    }
    return false;
}

std::optional<IsmPoolProgress> IsmPoolConsumer::progress() const {
    const auto sequence = progressSequence_.load();
    if (!sequence || sequence % 2) return {};
    const IsmPoolProgress progress{generation_.load(), through_.load()};
    if (progressSequence_.load() != sequence) return {};
    return progress;
}

IsmPoolStats IsmPoolConsumer::stats() const {
    return {batches_.load(), pulseEvents_.load(), overflow_.load(), overflowComplex_.load(),
            stale_.load(), staleComplex_.load(), rejected_.load(), rejectedComplex_.load(),
            continuity_.gaps(), continuity_.unlocated(), continuity_.skipped(), missing_.load()};
}
}  // namespace sdr
