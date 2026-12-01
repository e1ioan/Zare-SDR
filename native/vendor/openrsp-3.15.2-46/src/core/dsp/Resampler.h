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

// Arbitrary-ratio resampler for complex int16 streams (receivers with fixed hardware rates: the
// Airspy models). Polyphase windowed sinc (Kaiser, beta 7): kPhases phases of kTaps taps,
// interpolated linearly between neighbouring phases, cut off at 0.45 of the lower of the two rates
// (passband flat to about 0.38, stopband below -70 dB from 0.55). Output saturates to int16.
#pragma once

#include <cstddef>
#include <cstdint>
#include <vector>

namespace sdrplay {
namespace dsp {

class Resampler {
public:
    static constexpr int kTaps = 32;
    static constexpr int kPhases = 128;

    // inHz == outHz (or either 0): a pass-through. History cleared.
    void configure(double inHz, double outHz);
    bool active() const { return active_; }
    double inRate() const { return in_; }
    double outRate() const { return out_; }
    // History cleared, the output phase back to 0.
    void reset();
    // Resamples n input samples; the output samples are appended to oi / oq. Returns how many.
    std::size_t process(const std::int16_t *xi, const std::int16_t *xq, std::size_t n,
                        std::vector<std::int16_t> &oi, std::vector<std::int16_t> &oq);

private:
    bool active_ = false;
    double in_ = 0, out_ = 0;
    double step_ = 1;  // input samples per output sample
    double pos_ = 0;   // position of the next output, in input samples from hi_[0]
    std::vector<float> h_;           // (kPhases + 1) x kTaps
    std::vector<float> hi_, hq_;     // input history (kTaps samples kept between calls)
};

} // namespace dsp
} // namespace sdrplay
