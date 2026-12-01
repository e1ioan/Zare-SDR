// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 the OpenRSP authors
//
// This file is part of OpenRSP.
//
// OpenRSP is free software: you can redistribute it and/or modify it under the terms of the
// GNU General Public License as published by the Free Software Foundation, either version 3
// of the License, or (at your option) any later version.
//
// OpenRSP is distributed in the hope that it will be useful, but WITHOUT ANY WARRANTY; without
// even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
// GNU General Public License for more details.
//
// You should have received a copy of the GNU General Public License along with OpenRSP. If
// not, see <https://www.gnu.org/licenses/>.

// The RTL-SDR's AGC (the API's AGC on an RTL-SDR): the tuner stays on manual gain and the host steps
// it by the peak of the 8-bit samples it delivers, in place of the tuner's own AGC (the R820T's LNA
// and mixer loops run the gain up until a strong station overloads the converter).
//   - Cut: samples on the rail or a peak above kCeilingDb for kHotMs: by the peak's excess over
//     kTargetDb (a railing peak reads 0 dBFS, so at least 6 dB); at kGrossClip of the samples on the
//     rail the peak no longer measures anything and kGrossCutDb go at once.
//   - Climb: one gain step when the loudest second of the last kHoldSec, raised by that step, stays
//     at or below kTargetDb; only on seconds measured since the last change, at least kClimbAfterSec
//     of them. The gap between where a climb may land and where a cut starts is wider than any gain
//     step, so the loop does not hunt.
// block() reports what to do; the device turns dB into its tuner's steps.
#pragma once

#include <algorithm>
#include <cmath>
#include <cstddef>
#include <cstdint>

namespace sdrplay {
namespace device {
namespace rtlsdr {

class RtlAgc {
public:
    static constexpr double kTargetDb = -6.0;   // the peak's operating point, dBFS
    static constexpr double kCeilingDb = -1.0;
    static constexpr double kGrossClip = 0.10;  // fraction of I and Q samples on the rail
    static constexpr double kGrossCutDb = 18.0;
    static constexpr double kRailFrac = 1e-4;
    static constexpr double kHotMs = 100.0;
    static constexpr double kSettleMs = 200.0;  // after a change, before measuring again
    static constexpr int kHoldSec = 5;
    static constexpr int kClimbAfterSec = 2;

    struct Decision {
        double cutDb = 0;      // > 0: take at least this much gain off (at least one step)
        double headroomDb = 0; // > 0: a step up of at most this much is allowed
    };

    void reset()
    {
        settleMs_ = kSettleMs;
        hotMs_ = 0;
        secMs_ = 0;
        secPeak_ = -99;
        n_ = 0;
    }
    // One block of n I/Q pairs (8-bit offset binary, 127.5 = 0) lasting ms.
    Decision block(const std::uint8_t *p, std::size_t n, double ms)
    {
        Decision d;
        if (!p || n == 0) return d;
        int peak = 0;
        std::size_t rail = 0;
        for (std::size_t i = 0; i < 2 * n; ++i) {
            const int x = std::abs(2 * static_cast<int>(p[i]) - 255); // 2 |v - 127.5|, 1..255
            peak = std::max(peak, x);
            rail += x >= 253;
        }
        peakDb_ = 20.0 * std::log10(peak / 255.0);
        const double railFrac = static_cast<double>(rail) / static_cast<double>(2 * n);
        if (railFrac >= kGrossClip) {
            d.cutDb = std::max(kGrossCutDb, -kTargetDb);
            return changed(d);
        }
        if (settleMs_ > 0) {
            settleMs_ -= ms;
            return d;
        }
        if (railFrac > kRailFrac || peakDb_ > kCeilingDb) {
            hotMs_ += ms;
            if (hotMs_ >= kHotMs) {
                d.cutDb = std::max(railFrac > kRailFrac ? -kTargetDb : 1.0, peakDb_ - kTargetDb);
                return changed(d);
            }
        } else {
            hotMs_ = 0;
        }
        secPeak_ = std::max(secPeak_, peakDb_);
        secMs_ += ms;
        if (secMs_ < 1000.0) return d;
        held_[n_ % kHoldSec] = secPeak_;
        ++n_;
        secMs_ = 0;
        secPeak_ = -99;
        if (n_ < kClimbAfterSec) return d;
        double held = -99;
        for (int i = 0; i < std::min(n_, kHoldSec); ++i) held = std::max(held, held_[i]);
        if (held < kTargetDb) d.headroomDb = kTargetDb - held;
        return d;
    }
    // A gain change made (by this AGC or by hand): the peaks measured before it no longer apply.
    void gainChanged() { reset(); }
    double peakDb() const { return peakDb_; }

private:
    Decision changed(Decision d)
    {
        reset();
        return d;
    }
    double settleMs_ = kSettleMs, hotMs_ = 0, secMs_ = 0, secPeak_ = -99, peakDb_ = -99;
    double held_[kHoldSec] = {};
    int n_ = 0;
};

} // namespace rtlsdr
} // namespace device
} // namespace sdrplay
