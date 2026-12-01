// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once
#include "../consumers/output_signal.h"
#include "../consumers/stream_boundary.h"
#include "../pool/iq_pool.h"
#include <algorithm>
#include <vector>

namespace sdr::signal_id {
// The pool worker only copies normalized samples. DSP runs on the request's
// reader thread, after the pool has released the lease. One SPSC queue per
// request.
class Tap final : public IqConsumer {
  struct Entry {
    BlockMeta meta{};
    uint64_t epoch = 0;
  };
  const uint32_t block_;
  std::vector<Entry> entries_;
  std::vector<cf32> data_;
  std::atomic<uint64_t> read_{0}, write_{0}, progress_{0}, through_{0};
  std::atomic<uint32_t> generation_{0};
  std::atomic<bool> retired_{false};
  bool overflow_ = false;
  consumer_detail::Continuity continuity_;

public:
  OutputSignal signal;
  std::atomic<uint64_t> drops{0};
  Tap(unsigned block, unsigned queue)
      : block_(block), entries_(queue), data_(size_t(block) * queue) {}
  ConsumerSpec spec() const override { return {}; }
  void reconfigure(const BlockMeta &meta) override {
    continuity_.reconfigure(meta);
    signal.notify();
  }
  void gap(const IqGap &gap) override {
    continuity_.gap(gap);
    signal.notify();
  }
  void process(const cf32 *iq, const BlockMeta &m) override {
    if (retired_.load(std::memory_order_acquire))
      return;
    const auto w = write_.load(std::memory_order_relaxed);
    if (m.count > block_ ||
        w - read_.load(std::memory_order_acquire) >= entries_.size()) {
      ++drops;
      if (!overflow_)
        continuity_.advance();
      overflow_ = true;
    } else {
      auto slot = w % entries_.size();
      std::copy_n(iq, m.count, data_.data() + slot * block_);
      entries_[slot] = {m, epoch()};
      write_.store(w + 1, std::memory_order_release);
      continuity_.published();
      overflow_ = false;
    }
    ++progress_;
    generation_ = m.generation;
    through_ = m.first + m.count;
    ++progress_;
    signal.notify();
  }
  bool next(cf32 *dest, BlockMeta &meta, uint64_t &stamp) {
    auto r = read_.load(std::memory_order_relaxed);
    while (r != write_.load(std::memory_order_acquire)) {
      const auto slot = r % entries_.size();
      const auto entry = entries_[slot];
      if (current(entry.epoch)) {
        meta = entry.meta;
        stamp = entry.epoch;
        std::copy_n(data_.data() + slot * block_, meta.count, dest);
        read_.store(r + 1, std::memory_order_release);
        return true;
      }
      read_.store(++r, std::memory_order_release);
    }
    return false;
  }
  bool reached(unsigned gen, uint64_t end) const {
    const auto seq = progress_.load();
    return seq && !(seq & 1) && generation_ == gen && through_ >= end &&
           progress_.load() == seq;
  }
  uint64_t epoch() const { return continuity_.epoch(); }
  uint64_t skips() const { return continuity_.skipped(); }
  bool current(uint64_t e) const { return !retired_ && e && e == epoch(); }
  void retire() {
    retired_ = true;
    signal.notify();
  }
};
} // namespace sdr::signal_id
