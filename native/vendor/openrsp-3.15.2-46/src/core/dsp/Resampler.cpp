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

#include "core/dsp/Resampler.h"

#include <algorithm>
#include <cmath>

namespace sdrplay {
namespace dsp {

namespace {

constexpr double kPi = 3.14159265358979323846;
constexpr double kBeta = 7.0;

// Modified Bessel function of the first kind, order 0 (series).
double besselI0(double x)
{
    double sum = 1, term = 1;
    const double q = x * x / 4;
    for (int k = 1; k < 64; ++k) {
        term *= q / (static_cast<double>(k) * k);
        sum += term;
        if (term < sum * 1e-17) break;
    }
    return sum;
}

std::int16_t sat(float v)
{
    const float r = std::nearbyint(v);
    return static_cast<std::int16_t>(r > 32767.f ? 32767.f : r < -32768.f ? -32768.f : r);
}

} // namespace

void Resampler::configure(double inHz, double outHz)
{
    in_ = inHz;
    out_ = outHz;
    active_ = inHz > 0 && outHz > 0 && inHz != outHz;
    hi_.clear();
    hq_.clear();
    pos_ = 0;
    if (!active_) return;
    step_ = inHz / outHz;
    // cut-off relative to the input rate: 0.45 of the lower rate
    const double fc = 0.45 * std::min(inHz, outHz) / inHz;
    h_.assign(static_cast<std::size_t>(kPhases + 1) * kTaps, 0.f);
    const double i0b = besselI0(kBeta);
    const double half = (kTaps - 1) / 2.0;
    for (int p = 0; p <= kPhases; ++p) {
        // phase p: the output lies p / kPhases of a sample after tap centre
        const double frac = static_cast<double>(p) / kPhases;
        double sum = 0;
        float *row = &h_[static_cast<std::size_t>(p) * kTaps];
        for (int k = 0; k < kTaps; ++k) {
            const double t = k - half - frac;
            const double x = 2 * fc * t;
            const double sinc = std::fabs(x) < 1e-12 ? 1.0 : std::sin(kPi * x) / (kPi * x);
            const double r = t / (half + 1);
            const double w = std::fabs(r) >= 1 ? 0 : besselI0(kBeta * std::sqrt(1 - r * r)) / i0b;
            const double v = 2 * fc * sinc * w;
            row[k] = static_cast<float>(v);
            sum += v;
        }
        // unity gain at DC for every phase
        for (int k = 0; k < kTaps; ++k) row[k] = static_cast<float>(static_cast<double>(row[k]) / sum);
    }
    reset();
}

void Resampler::reset()
{
    hi_.assign(kTaps, 0.f);
    hq_.assign(kTaps, 0.f);
    pos_ = 0;
}

std::size_t Resampler::process(const std::int16_t *xi, const std::int16_t *xq, std::size_t n,
                               std::vector<std::int16_t> &oi, std::vector<std::int16_t> &oq)
{
    if (!active_) {
        oi.insert(oi.end(), xi, xi + n);
        oq.insert(oq.end(), xq, xq + n);
        return n;
    }
    // hi_ / hq_: kTaps kept samples followed by the new ones
    const std::size_t keep = kTaps;
    hi_.resize(keep + n);
    hq_.resize(keep + n);
    for (std::size_t k = 0; k < n; ++k) {
        hi_[keep + k] = xi[k];
        hq_[keep + k] = xq[k];
    }
    const std::size_t total = keep + n;
    std::size_t produced = 0;
    // an output at position pos_ uses the kTaps samples from floor(pos_)
    while (pos_ + kTaps <= static_cast<double>(total)) {
        const double fl = std::floor(pos_);
        const std::size_t base = static_cast<std::size_t>(fl);
        const double ph = (pos_ - fl) * kPhases;
        const int p0 = static_cast<int>(ph);
        const float a = static_cast<float>(ph - p0);
        const float *r0 = &h_[static_cast<std::size_t>(p0) * kTaps];
        const float *r1 = r0 + kTaps;
        const float *si = &hi_[base];
        const float *sq = &hq_[base];
        float accI = 0, accQ = 0;
        for (int k = 0; k < kTaps; ++k) {
            const float c = r0[k] + a * (r1[k] - r0[k]);
            accI += c * si[k];
            accQ += c * sq[k];
        }
        oi.push_back(sat(accI));
        oq.push_back(sat(accQ));
        ++produced;
        pos_ += step_;
    }
    // keep the last kTaps samples (the next output starts in them: its position stays >= 0);
    // positions move by what was dropped
    const std::size_t drop = total - keep;
    std::copy(hi_.begin() + static_cast<std::ptrdiff_t>(drop), hi_.end(), hi_.begin());
    std::copy(hq_.begin() + static_cast<std::ptrdiff_t>(drop), hq_.end(), hq_.begin());
    hi_.resize(keep);
    hq_.resize(keep);
    pos_ -= static_cast<double>(drop);
    return produced;
}

} // namespace dsp
} // namespace sdrplay
