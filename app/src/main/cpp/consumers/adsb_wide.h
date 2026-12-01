// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once
#include "../../../../../native/common/complex_rate_converter.h"
#include "adsb_magnitude.h"
#include <array>

namespace sdr::adsb_detail {

// Suppress adjacent-band energy before magnitude detection.
class WideChannel {
public:
    static rate_conversion::Specification profile(uint32_t rate) {
        return rate_conversion::blackman(rate, scannerRate(rate), channelTaps(rate), 900000);
    }
    explicit WideChannel(uint32_t rate, int64_t offset = 0)
        : grid_(rate), converter_(profile(rate)), tail_(grid_.taps), skip_(grid_.skip),
          translate_(offset != 0), step_(std::polar(1.0, -2 * 3.14159265358979323846 * offset / rate)) {}
    uint64_t produced() const { return outputCount_; }
    void reset() {
        converter_.reset();
        skip_ = grid_.skip;
        oscillator_ = {1, 0};
        inputCount_ = outputCount_ = 0;
    }

    unsigned process(const cf32* samples, unsigned count, Magnitude& magnitude, double* out) {
        // Save only the final support for a possible natural end. No slot pointers escape.
        const auto taps = grid_.taps;
        const auto keep = std::min(count, taps);
        if (keep < taps) std::move(tail_.begin() + keep, tail_.end(), tail_.begin());
        if (!translate_) std::copy_n(samples + count - keep, keep, tail_.end() - keep);
        unsigned written = 0;
        for (unsigned i = 0; i < count; ++i) {
            auto sample = samples[i];
            if (translate_) {
                sample *= cf32(oscillator_);
                oscillator_ *= step_;
                if (((inputCount_ + i + 1) & 4095) == 0) oscillator_ /= std::abs(oscillator_);
                if (i >= count - keep) tail_[taps - (count - i)] = sample;
            }
            cf32 iq;
            if (!converter_.push(sample, iq)) continue;
            if (skip_) { --skip_; continue; }
            out[written++] = magnitude.process(iq);
        }
        inputCount_ += count;
        outputCount_ += written;
        return written;
    }

    // Detached worker, natural EOF only. Evaluate the remaining IN-record grid
    // points using the same phase taps restricted to recorded IQ. Renormalize
    // their DC gain. No samples after the fence and no filter tail on cancellation.
    unsigned finish(Magnitude& magnitude, double* out) {
        unsigned written = 0;
        const auto p = grid_.p, q = grid_.q;
        // A partial final cell is sampled inside observed support. Frame admission
        // must still pass the original input fence, including its final bit.
        while (inputCount_ && int64_t(2 * outputCount_ * p) + grid_.leftTwice < int64_t(2 * inputCount_ * q)) {
            const auto center = std::min(outputCount_ * p + grid_.firstCenter, (inputCount_ - 1) * q);
            const auto phase = (q - center % q) % q;
            const int64_t first = int64_t((center + q - 1) / q) - grid_.delay;
            const auto* coefficients = converter_.plan().coefficients(phase);
            cf32 sum{};
            float weight = 0;
            for (auto n = std::max<int64_t>(0, first); n < int64_t(inputCount_); ++n) {
                const auto coefficient = coefficients[n - first];
                sum += tail_[grid_.taps - (inputCount_ - n)] * coefficient;
                weight += coefficient;
            }
            out[written++] = magnitude.process(sum / weight);
            ++outputCount_;
        }
        return written;
    }

private:
    WideGrid grid_;
    rate_conversion::Converter<cf32> converter_;
    std::vector<cf32> tail_;
    unsigned skip_;
    const bool translate_;
    const std::complex<double> step_;
    std::complex<double> oscillator_{1, 0};
    uint64_t inputCount_ = 0, outputCount_ = 0;
};
} // namespace sdr::adsb_detail
