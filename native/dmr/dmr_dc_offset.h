// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once
#include <cmath>
#include <complex>

namespace zare {
// RF-center DC can swamp the polar discriminator. Estimate on the input IQ
// grid, so observation intervals do not depend on USB or replay block size.
class DmrDcOffset {
public:
    explicit DmrDcOffset(int rate) : windowSamples_(rate / 100) {}

    void reset() {
        count_ = 0;
        sum_ = {};
        energy_ = 0;
        previousMean_ = {};
        previousDominant_ = false;
        correction_ = {};
    }

    std::complex<float> process(std::complex<float> input) {
        const auto output = input - correction_;
        const std::complex<double> sample(input);
        sum_ += sample;
        energy_ += std::norm(sample);
        if (++count_ == windowSamples_) finishWindow();
        return output;
    }

private:
    void finishWindow() {
        const auto mean = sum_ / double(windowSamples_);
        const double dcPower = std::norm(mean);
        // Require two 10 ms observations with >90% of wideband power at DC
        // and mean vectors agreeing within 10% in amplitude (complex distance).
        const bool dominant = dcPower * windowSamples_ > 0.90 * energy_;
        const bool stable = std::norm(mean - previousMean_) <= 0.01 * dcPower;
        if (dominant && previousDominant_ && stable) {
            correction_ = static_cast<std::complex<float>>((mean + previousMean_) * 0.5);
        } else {
            correction_ = {};
        }
        previousMean_ = mean;
        previousDominant_ = dominant;
        count_ = 0;
        energy_ = 0;
        sum_ = {};
    }

    const int windowSamples_;
    int count_ = 0;
    double energy_ = 0;
    std::complex<double> sum_{}, previousMean_{};
    std::complex<float> correction_{};
    bool previousDominant_ = false;
};
}
