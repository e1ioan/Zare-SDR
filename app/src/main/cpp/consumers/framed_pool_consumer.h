// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once
#include "../../../../../native/common/input_rates.h"
#include "../pool/iq_pool.h"
#include "output_signal.h"
#include "stream_boundary.h"

namespace sdr {
template <class Frame> struct FramedOutput {
  Frame frame;
  uint64_t epoch;
  uint32_t generation;
};
template <class Modem, class Frame>
class FramedPoolConsumer final : public IqConsumer {
public:
  FramedPoolConsumer(uint32_t rate, int64_t center, int offset,
                     uint32_t capacity);
  ConsumerSpec spec() const override { return {}; }
  void process(const cf32 *, const BlockMeta &) override;
  void reconfigure(const BlockMeta &) override;
  void gap(const IqGap &) override;
  bool read(FramedOutput<Frame> &);
  bool reached(uint32_t generation, uint64_t through) const;
  uint64_t epoch() const { return continuity_.epoch(); }
  bool current(uint64_t epoch) const {
    return !retired_ && epoch != 0 && this->epoch() == epoch;
  }
  void retire() {
    retired_ = true;
    signal.notify();
  }
  OutputSignal signal;
  std::atomic<uint64_t> drops{0};
  uint64_t skips() const { return continuity_.skipped(); }
  uint64_t gaps() const { return continuity_.gaps(); }
  uint64_t unknownGaps() const { return continuity_.unlocated(); }
  uint64_t ingressDroppedBlocks() const {
    return ingressDrops_.load(std::memory_order_relaxed);
  }
  const uint32_t rate;
  const int64_t center;

private:
  Modem modem_;
  std::vector<FramedOutput<Frame>> queue_;
  consumer_detail::Continuity continuity_;
  std::atomic<uint64_t> ingressDrops_{0};
  bool reset_ = true;
  std::atomic<bool> retired_{false};
  std::atomic<uint64_t> read_{0}, write_{0}, seq_{0}, through_{0};
  std::atomic<uint32_t> generation_{0};
};
template <class Modem, class Frame>
FramedPoolConsumer<Modem, Frame>::FramedPoolConsumer(uint32_t hz,
                                                     int64_t centerHz,
                                                     int offset,
                                                     uint32_t capacity)
    : rate(hz), center(centerHz), modem_(hz, offset) {
  if (!capacity || capacity > IqPool::Config::kMaxSlots)
    throw std::invalid_argument("Frame queue capacity");
  queue_.resize(capacity);
}
template <class Modem, class Frame>
void FramedPoolConsumer<Modem, Frame>::reconfigure(const BlockMeta &meta) {
  continuity_.reconfigure(meta);
  reset_ = true;
  signal.notify();
}
template <class Modem, class Frame>
void FramedPoolConsumer<Modem, Frame>::gap(const IqGap &gap) {
  ingressDrops_.fetch_add(gap.incomingDroppedBlocks.value_or(0),
                          std::memory_order_relaxed);
  continuity_.gap(gap);
  reset_ = true;
  signal.notify();
}
template <class Modem, class Frame>
void FramedPoolConsumer<Modem, Frame>::process(const cf32 *iq,
                                               const BlockMeta &m) {
  if (retired_)
    return;
  if (m.sampleRate != rate || m.centerHz != center ||
      m.count > input_rates::blockLimit(rate)) {
    if (!reset_)
      continuity_.advance();
    reset_ = true;
  } else {
    if (reset_) {
      modem_.reset(m.first);
      reset_ = false;
    }
    Frame frame;
    for (uint32_t i = 0; i < m.count; ++i) {
      if (!modem_.push(iq[i], frame))
        continue;
      uint64_t pos = write_.load(std::memory_order_relaxed);
      if (pos - read_.load(std::memory_order_acquire) >= queue_.size()) {
        ++drops;
        continuity_.advance();
        reset_ = true;
        break;
      }
      queue_[pos % queue_.size()] = {frame, epoch(), m.generation};
      write_.store(pos + 1, std::memory_order_release);
      continuity_.published();
    }
  }
  ++seq_;
  generation_ = m.generation;
  through_ = m.first + m.count;
  ++seq_;
  signal.notify();
}
template <class Modem, class Frame>
bool FramedPoolConsumer<Modem, Frame>::read(FramedOutput<Frame> &out) {
  auto pos = read_.load(std::memory_order_relaxed);
  while (pos != write_.load(std::memory_order_acquire)) {
    out = queue_[pos % queue_.size()];
    read_.store(++pos, std::memory_order_release);
    if (current(out.epoch))
      return true;
  }
  return false;
}
template <class Modem, class Frame>
bool FramedPoolConsumer<Modem, Frame>::reached(uint32_t generation,
                                               uint64_t through) const {
  auto seq = seq_.load();
  return seq && !(seq & 1) && generation_ == generation &&
         through_ >= through && seq == seq_.load();
}
} // namespace sdr
