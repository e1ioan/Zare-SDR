// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once
#include "packet_stream.h"

namespace zare::rsp {
// Conservative whole-passband peak AGC. Only the acquisition owner calls this.
// Gain reduction increases on overload, decreases slowly after sustained headroom.
// No sample scaling, clock modification, LNA selection or decoder dependency.
class AutoIf {
public:
    enum State { Manual, Tracking, Pending, Held };
    void reset(bool enabled, int rate, int seed, bool toggle) {
        *this = AutoIf{};
        state = enabled ? Tracking : Manual;
        rate_ = rate;
        confirmed = commanded = seed; // startup programming, not hardware readback
        lastToggle_ = toggle;
    }
    void observe(bool toggle) {
        if (state == Pending && toggle == expected_) {
            state = Tracking;
            confirmed = commanded;
            ++acks;
            clearWindow();
        } else if (state == Tracking && toggle != lastToggle_) {
            // Unexpected hardware state; do not guess the next acknowledgement.
            hold();
        }
        lastToggle_ = toggle;
    }
    // Call only after observing all packet headers. Ignore blocks spanning a gain
    // acknowledgement or a gap, and never measure samples from a pending gain.
    int evaluate(const Block& b, bool wasPending) {
        if (state == Pending) {
            if (b.flags & (CounterGap | UnknownGap | QueueGap)) hold();
            else if ((pendingSamples_ += b.count) >= uint64_t(rate_)) hold();
        }
        if (state != Tracking || wasPending || b.flags) {
            clearWindow();
            return -1;
        }
        for (size_t i = 0; i < size_t(b.count) * 4; i += 2) {
            const int word = int(b.bytes[i]) | int(b.bytes[i + 1]) << 8;
            const int magnitude = word >= 32768 ? 65536 - word : word;
            peak_ = std::max(peak_, magnitude);
        }
        samples_ += b.count;
        if (samples_ < uint64_t(rate_ / 5)) return -1; // 200 ms sample-clock window
        const int peak = peak_;
        peak_ = 0; samples_ = 0;
        int next = confirmed;
        if (peak >= 16384) { // >= -6 dBFS component peak
            next += peak >= 30000 ? 6 : 3;
            quietWindows_ = 0;
        } else if (peak < 4096) { // < -18 dBFS for approximately 1 s
            if (++quietWindows_ >= 5) { --next; quietWindows_ = 0; }
        } else quietWindows_ = 0;
        next = std::clamp(next, 20, 59);
        return next == confirmed ? -1 : next;
    }
    void issued(int gain, bool expected) {
        commanded = gain;
        ++writes;
        expected_ = expected;
        pendingSamples_ = 0;
        clearWindow();
        if (expected == lastToggle_) hold(); // cannot distinguish stale from new
        else state = Pending;
    }
    void hold() { state = Held; ++holds; clearWindow(); }
    State state = Manual;
    int confirmed = 50, commanded = 50;
    uint64_t writes = 0, acks = 0, holds = 0;
private:
    void clearWindow() { samples_ = 0; peak_ = 0; quietWindows_ = 0; }
    int rate_ = 2000000, peak_ = 0, quietWindows_ = 0;
    uint64_t samples_ = 0, pendingSamples_ = 0;
    bool lastToggle_ = false, expected_ = false;
};
}
