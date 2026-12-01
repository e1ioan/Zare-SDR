// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once
#include "header.h"
#include <cstring>
namespace dstar {
enum Kind {
  HeaderFound = 1,
  Voice = 2,
  Eot = 3,
  Lost = 4,
  BadHeader = 5,
  Erased = 6
};
struct Frame {
  Kind kind{};
  uint64_t sample = 0;
  int fraction = 0;
  Header header{};
  bool hasHeader = false, sync = false, slipped = false;
  int slot = 0;
  std::array<uint8_t, 12> bytes{};
};

// Starts immediately after either RF-header sync or the slow-data sync triplet.
// The same parser and header acceptance are used in the receiver and in Signal
// ID.
class Stream {
  enum State { Search, HeaderBits, Frames } state_ = Search;
  Metrics metrics_{};
  std::array<uint8_t, 12> frame_{};
  Header repeat_{};
  int n_ = 0, slot_ = 0, misses_ = 0, repeatSize_ = 0, repeatAge_ = 0;
  bool aligned_ = false;
  uint64_t shift_ = 0;
  void clearRepeat() { repeatSize_ = repeatAge_ = 0; }
  void slow(Frame &out) {
    constexpr uint8_t mask[]{0x70, 0x4f, 0x93};
    for (unsigned i = 0; i < 3; ++i)
      out.bytes[9 + i] ^= mask[i];
    if (slot_ & 1) {
      std::copy_n(out.bytes.data() + 9, 3, half_.begin());
      return;
    }
    std::copy_n(out.bytes.data() + 9, 3, half_.begin() + 3);
    // GPS or text blocks may occupy intervening pairs and the RF sync slot
    // may fall inside a repeated header. Bound a partial header to 32 pairs.
    if (repeatSize_ && ++repeatAge_ > 32)
      clearRepeat();
    if (half_[0] >> 4 != 5)
      return;
    int length = half_[0] & 15;
    if (length != 5 && !(length == 1 && repeatSize_ == 40)) {
      clearRepeat();
      return;
    }
    if (length == 5 && repeatSize_ == 40) {
      std::memmove(repeat_.data(), repeat_.data() + 5, 35);
      repeatSize_ = 35;
    }
    std::copy_n(half_.data() + 1, length, repeat_.begin() + repeatSize_);
    repeatSize_ += length;
    if (repeatSize_ == 41) {
      if (validHeader(repeat_)) {
        out.header = repeat_;
        out.hasHeader = true;
      }
      clearRepeat();
    }
  }
  std::array<uint8_t, 6> half_{};

public:
  bool searching() const { return state_ == Search; }
  void reset() {
    state_ = Search;
    n_ = slot_ = misses_ = 0;
    aligned_ = false;
    shift_ = 0;
    clearRepeat();
  }
  void acquire(bool header) {
    reset();
    state_ = header ? HeaderBits : Frames;
    slot_ = header ? 0 : 1;
    aligned_ = !header;
    frame_.fill(0);
  }
  bool push(float metric, Frame &out) {
    if (state_ == Search)
      return false;
    if (state_ == HeaderBits) {
      metrics_[n_++] = std::clamp(metric, -3.f, 3.f);
      if (n_ < 660)
        return false;
      out = {};
      if (!decodeHeader(metrics_, out.header)) {
        out.kind = BadHeader;
        reset();
      } else {
        out.hasHeader = true;
        out.kind = HeaderFound;
        acquire(false);
        slot_ = 0;
      }
      return true;
    }
    bool bit = metric > 0;
    shift_ = (shift_ << 1) | bit;
    if (bit)
      frame_[n_ / 8] |= uint8_t(1u << (n_ % 8));
    ++n_;
    // EOT may replace a DV frame or follow its 72 voice bits (across the
    // boundary).
    if ((n_ == 48 || n_ == 24) &&
        __builtin_popcountll((shift_ ^ 0xaaaaaaaa135eULL) &
                             0xffffffffffffULL) <= 1) {
      out = {};
      out.kind = Eot;
      reset();
      return true;
    }
    bool marker =
        __builtin_popcount(unsigned(shift_ ^ 0xaab468u) & 0xffffff) <= 1;
    // Permit a small bit slip at the scheduled sync, never reframe on payload
    // alone.
    if (!slot_ && marker && n_ >= 94 && n_ <= 96) {
      out = {};
      out.kind = n_ == 96 ? Voice : Erased;
      out.slipped = n_ != 96;
      out.bytes = frame_;
      out.sync = true;
      if (out.slipped || !aligned_)
        clearRepeat();
      aligned_ = true;
      misses_ = 0;
      slot_ = 1;
      n_ = 0;
      frame_.fill(0);
      return true;
    }
    if (slot_ == 1 && !aligned_ && n_ <= 2 && marker) {
      aligned_ = true;
      misses_ = 0;
      clearRepeat();
      n_ = 0;
      frame_.fill(0);
      return false;
    }
    if (n_ < 96)
      return false;
    out = {};
    out.bytes = frame_;
    out.slot = slot_;
    if (!slot_) {
      ++misses_;
      aligned_ = false;
      clearRepeat();
    }
    out.kind = aligned_ ? Voice : Erased;
    if (misses_ >= 2) {
      out.kind = Lost;
      reset();
      return true;
    }
    if (aligned_ && slot_)
      slow(out);
    slot_ = (slot_ + 1) % 21;
    n_ = 0;
    frame_.fill(0);
    return true;
  }
};
} // namespace dstar
