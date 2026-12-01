// SPDX-License-Identifier: GPL-3.0-or-later
#include "adsb_pool_consumer.h"

#include "../pool/iq_pool.h"
#include <algorithm>
#include <stdexcept>

namespace sdr {
namespace {
uint32_t checkedQueueSize(uint32_t rate, int64_t center, uint32_t count) {
    if (!adsb_detail::fits(rate, center))
        throw std::invalid_argument("Unsupported ADS-B pool rate or center");
    if (!count || count > IqPool::Config::kMaxSlots)
        throw std::invalid_argument("Invalid ADS-B pool queue size");
    return count;
}
}

AdsbPoolConsumer::AdsbPoolConsumer(uint32_t rate, int64_t center, uint32_t queueBlocks)
    : rate_(rate), center_(center), queueBlocks_(checkedQueueSize(rate, center, queueBlocks)), magnitude_(adsb_detail::scannerRate(rate)),
      wide_(adsb_detail::converted(rate, center) ? std::make_unique<adsb_detail::WideChannel>(rate, adsb_detail::kCenterHz - center) : nullptr),
      queue_(std::make_unique<AdsbPoolBatch[]>(queueBlocks_)) {}

void AdsbPoolConsumer::gap(const IqGap& gap) {
    continuity_.gap(gap);
    if (gap.missing)
        missing_.fetch_add(gap.missing->end - gap.missing->first, std::memory_order_relaxed);
    needReset_ = true;
    outputSignal_.notify();
}

void AdsbPoolConsumer::reconfigure(const BlockMeta& meta) {
    continuity_.reconfigure(meta);
    needReset_ = true;
    outputSignal_.notify();
}

void AdsbPoolConsumer::resetAtNextInput() {
    if (!needReset_) continuity_.advance();
    needReset_ = true;
}

void AdsbPoolConsumer::process(const cf32* samples, const BlockMeta& meta) {
    if (retired_.load(std::memory_order_acquire)) return;
    consume(samples, meta);
    inputComplex_.fetch_add(meta.count, std::memory_order_relaxed);
    // Bracket the generation and exclusive index with the same SC sequence.
    progressSequence_.fetch_add(1);
    generation_.store(meta.generation);
    through_.store(meta.first + meta.count);
    progressSequence_.fetch_add(1);
    outputSignal_.notify();
}

void AdsbPoolConsumer::consume(const cf32* samples, const BlockMeta& meta) {
    if (meta.sampleRate != rate_ || meta.centerHz != center_ ||
        !meta.count || meta.count > kMaxIqComplex ||
        meta.first > (uint64_t{1} << 50) - meta.count) {
        rejected_.fetch_add(1, std::memory_order_relaxed);
        rejectedComplex_.fetch_add(meta.count, std::memory_order_relaxed);
        resetAtNextInput();
        return;
    }
    const auto pos = write_.load(std::memory_order_relaxed);
    const auto queued = pos - read_.load(std::memory_order_acquire);
    if (queued == queueBlocks_) {
        overflow_.fetch_add(1, std::memory_order_relaxed);
        overflowComplex_.fetch_add(meta.count, std::memory_order_relaxed);
        resetAtNextInput();
        return;
    }

    if (needReset_) {
        origin_ = meta.first;
        magnitude_.reset();
        if (wide_) wide_->reset();
    }
    needReset_ = false;
    auto& batch = queue_[pos % queueBlocks_];
    batch.epoch = epoch();
    batch.input = meta;
    batch.origin = origin_;
    if (wide_) {
        batch.scannerFirst = wide_->produced();
        batch.scannerCount = wide_->process(samples, meta.count, magnitude_, batch.magnitudes.data());
    } else {
        batch.scannerFirst = meta.first;
        batch.scannerCount = meta.count;
        for (uint32_t n = 0; n < meta.count; ++n)
            batch.magnitudes[n] = magnitude_.process(samples[n]);
    }
    if (queued + 1 > peakQueue_.load(std::memory_order_relaxed))
        peakQueue_.store(queued + 1, std::memory_order_relaxed);
    batches_.fetch_add(1, std::memory_order_relaxed);
    magnitudes_.fetch_add(batch.scannerCount, std::memory_order_relaxed);
    write_.store(pos + 1, std::memory_order_release);
    continuity_.published();
}

void AdsbPoolConsumer::retire() {
    retired_.store(true, std::memory_order_release);
    outputSignal_.notify();
}

bool AdsbPoolConsumer::current(uint64_t requested) const {
    return requested && !retired_.load(std::memory_order_acquire) && requested == epoch();
}

bool AdsbPoolConsumer::read(AdsbPoolBatch& out) {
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
            out.origin = batch.origin;
            out.scannerFirst = batch.scannerFirst;
            out.scannerCount = batch.scannerCount;
            std::copy_n(batch.magnitudes.begin(), batch.scannerCount, out.magnitudes.begin());
        }
        read_.store(++pos, std::memory_order_release);
        if (copied && current(batchEpoch)) return true;
        stale_.fetch_add(1, std::memory_order_relaxed);
        staleComplex_.fetch_add(count, std::memory_order_relaxed);
    }
    return false;
}

bool AdsbPoolConsumer::finishObserved(AdsbPoolBatch& last) {
    if (!wide_ || needReset_ || !current(last.epoch)) return false;
    const auto first = wide_->produced();
    const auto count = wide_->finish(magnitude_, last.magnitudes.data());
    if (!count) return false;
    last.input.first += last.input.count;
    last.input.count = 0;
    last.scannerFirst = first;
    last.scannerCount = count;
    magnitudes_.fetch_add(count, std::memory_order_relaxed);
    return true;
}

std::optional<AdsbPoolProgress> AdsbPoolConsumer::progress() const {
    const auto sequence = progressSequence_.load();
    if (!sequence || sequence % 2) return {};
    const AdsbPoolProgress progress{generation_.load(), through_.load()};
    if (progressSequence_.load() != sequence) return {};
    return progress;
}

AdsbPoolStats AdsbPoolConsumer::stats() const {
    return {batches_.load(), magnitudes_.load(), overflow_.load(), overflowComplex_.load(),
            stale_.load(), staleComplex_.load(), rejected_.load(), rejectedComplex_.load(),
            continuity_.gaps(), continuity_.unlocated(), continuity_.skipped(), missing_.load(), peakQueue_.load(), inputComplex_.load()};
}
}  // namespace sdr
