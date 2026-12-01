// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once

#include "../../../../../native/common/complex_rate_converter.h"
#include "../../../../../native/common/input_rates.h"

#include <algorithm>
#include <cmath>
#include <cstdint>
#include <memory>
#include <vector>

namespace sdr::rs41_detail {
inline constexpr int kMaxComplex = 16384;
inline constexpr int kDiscriminatorRate = 64000;
inline constexpr int kMaxDiscriminator = 1024;

inline bool acceptsRate(uint32_t rate) { return input_rates::accepts(rate) && rate % 64000 == 0 &&
        input_rates::blockLimit(rate) == kMaxComplex; }

inline bool acceptsCenter(int64_t center) {
    return center >= 400150000 && center <= 406000000;
}

inline bool accepts(uint32_t rate, int64_t center) {
    return acceptsRate(rate) && acceptsCenter(center);
}

inline bool acceptsPool(uint32_t rate, int64_t center) {
    return input_rates::accepts(rate) && acceptsCenter(center);
}

constexpr double pi = 3.14159265358979323846;
// SIMD keeps the I and Q sums separate and preserves tap order and precision.
using ComplexPair = double __attribute__((vector_size(16)));

class Fir {
    rate_conversion::Converter<ComplexPair, double> converter_;
public:
    Fir(int size, double cutoff, double rate, int factor)
        : converter_(rate_conversion::hamming(uint32_t(rate), uint32_t(rate) / factor, size, cutoff)) {}
    void reset() { converter_.reset(); }
    bool push(double real, double imag, ComplexPair& output) {
        return converter_.push(ComplexPair{real, imag}, output);
    }
};

class Discriminator {
    std::unique_ptr<rate_conversion::Converter<std::complex<float>>> rational_;
    Fir filter_;
    double previousR_ = 0;
    double previousI_ = 0;
    bool havePrevious_ = false;

    Discriminator(int rate, uint32_t originalRate)
        : rational_(!input_rates::integerDecimable(originalRate, 64000) ? std::make_unique<rate_conversion::Converter<std::complex<float>>>(
                  rate_conversion::coarse256(originalRate, rate_conversion::Grid::Floor)) : nullptr),
          filter_(32 * (rate / kDiscriminatorRate) + 1, 12000, rate, rate / kDiscriminatorRate) {}

public:
    explicit Discriminator(int rate)
        : Discriminator(input_rates::branchInput(rate, 64000), rate) {}

    void reset() {
        if (rational_) rational_->reset();
        filter_.reset();
        previousR_ = previousI_ = 0;
        havePrevious_ = false;
    }

    bool push(double real, double imag, double& output) {
        if (rational_) {
            std::complex<float> sample;
            if (!rational_->push({float(real), float(imag)}, sample)) return false;
            real = sample.real();
            imag = sample.imag();
        }
        ComplexPair filtered{};
        if (!filter_.push(real, imag, filtered)) return false;
        const auto x = filtered[0];
        const auto y = filtered[1];
        const bool produced = havePrevious_;
        if (produced)
            output = std::atan2(y * previousR_ - x * previousI_, x * previousR_ + y * previousI_);
        previousR_ = x;
        previousI_ = y;
        havePrevious_ = true;
        return produced;
    }
};

}  // namespace sdr::rs41_detail
