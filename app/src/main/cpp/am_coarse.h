#pragma once

#include "wfm.h"
#include "../../../../native/common/input_rates.h"
#include "../../../../native/common/complex_rate_converter.h"

namespace sdr {
// Preserve the existing ceil / oldest-first Float arithmetic. The integer FIR
// and rational converter have identical tap order and normalization at integer ratios.
class AmCoarse {
    std::optional<FirDecimator<std::complex<float>>> integer_;
    std::unique_ptr<rate_conversion::Converter<std::complex<float>>> rational_;
public:
    explicit AmCoarse(int rate) {
        if (input_rates::integerDecimable(rate, 256000))
            integer_.emplace(48 * (rate / 256000) + 1, 100000, rate, rate / 256000);
        else rational_ = std::make_unique<rate_conversion::Converter<std::complex<float>>>(
            rate_conversion::coarse256(rate, rate_conversion::Grid::Ceil));
    }
    void reset() {
        if (integer_) integer_->reset(); else rational_->reset();
    }
    bool push(std::complex<float> sample, std::complex<float>& out) {
        return integer_ ? integer_->push(sample, out) : rational_->push(sample, out);
    }
};
}
