// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once

#include "../../../../../native/common/complex_rate_converter.h"
#include "../../../../../native/common/input_rates.h"

#include <algorithm>
#include <array>
#include <cmath>
#include <complex>
#include <cstdint>
#include <memory>
#include <optional>
#include <vector>

namespace sdr::ism_detail {
inline constexpr int kMaxComplex = 16384;
inline constexpr int kEnvelopeRate = 256000;
inline constexpr int kMaxEvents = 4096;

inline bool acceptsRate(uint32_t rate) { return input_rates::accepts(rate) && rate % 256000 == 0 &&
        input_rates::blockLimit(rate) == kMaxComplex; }

inline bool acceptsCenter(int64_t center) {
    return (center >= 433050000 && center <= 434790000) ||
           (center >= 863000000 && center <= 870000000);
}

inline bool accepts(uint32_t rate, int64_t center) {
    return acceptsRate(rate) && acceptsCenter(center);
}

inline bool acceptsPool(uint32_t rate, int64_t center) {
    return input_rates::accepts(rate) && rate > 2 * 165000 && acceptsCenter(center);
}

constexpr double pi=3.14159265358979323846;
// Each lane is one complex component. SIMD executes the two independent sums
// together without reassociating taps or reducing precision (ARM64 NEON/x86 SSE2).
using ComplexPair=double __attribute__((vector_size(16)));
struct Fir {
    rate_conversion::Converter<ComplexPair, double> converter;
    double real = 0, imag = 0;
    Fir(int size, double cutoff, double rate, int factor)
        : converter(rate_conversion::hamming(uint32_t(rate), uint32_t(rate) / factor, size, cutoff)) {}
    void reset() {
        converter.reset();
        real = imag = 0;
    }
    bool push(double r, double i) {
        ComplexPair output{};
        if (!converter.push(ComplexPair{r, i}, output)) return false;
        real = output[0];
        imag = output[1];
        return true;
    }
};
// At most one event per envelope tick. A falling edge starts a zero-length
// low, and a rising edge ends it, so neither also emits a crossing that tick.
struct PulseBatch {
    std::array<int32_t, kMaxEvents> types{}, offsetsComplex{};
    std::array<double, kMaxEvents> highs{}, gaps{};
    int count = 0;

    void emit(int type, double high, double gap, int offsetComplex) {
        types[count] = type;
        highs[count] = high;
        gaps[count] = gap;
        offsetsComplex[count++] = offsetComplex;
    }

    void copyTo(PulseBatch& dest) const {
        dest.count = count;
        std::copy_n(types.begin(), count, dest.types.begin());
        std::copy_n(offsetsComplex.begin(), count, dest.offsetsComplex.begin());
        std::copy_n(highs.begin(), count, dest.highs.begin());
        std::copy_n(gaps.begin(), count, dest.gaps.begin());
    }
};

class Envelope {
    const int rate_;
    const int minEdgeTicks_;
    std::unique_ptr<rate_conversion::Converter<std::complex<float>>> rational_;
    std::optional<Fir> filter_;
    int64_t envelopeTick_ = 0;
    static constexpr std::array<double, 14> thresholds{
        650, 1250, 1300, 1700, 2400, 2800, 3100, 4000, 5000, 5500, 7500, 9500, 12000, 15000};
    int nextThreshold_ = 0;
    bool level_ = false, haveHigh_ = false;
    int64_t edge_ = 0;
    double smooth_ = 0, noise_ = 0, peak_ = .004, highWidth_ = 0;
    double dcReal_ = 0, dcImag_ = 0;

public:
    explicit Envelope(int rate)
        : rate_(!input_rates::integerDecimable(rate, 256000) ? kEnvelopeRate : rate),
          minEdgeTicks_(!input_rates::integerDecimable(rate, 256000) ? (kEnvelopeRate + 39999) / 40000 : rate / 40000),
          filter_(!input_rates::integerDecimable(rate, 256000) ? std::optional<Fir>{} : std::optional<Fir>{
              std::in_place, 16 * (rate / kEnvelopeRate) + 1, 100000, rate, rate / kEnvelopeRate}) {
        if (!input_rates::integerDecimable(rate, 256000)) rational_ = std::make_unique<rate_conversion::Converter<std::complex<float>>>(
                  rate_conversion::coarse256(rate, rate_conversion::Grid::Floor));

    }

    void reset(int64_t firstComplex) {
        if (rational_) rational_->reset();
        else filter_->reset();
        envelopeTick_ = 0;
        nextThreshold_ = 0;
        level_ = haveHigh_ = false;
        edge_ = rational_ ? 0 : firstComplex;
        smooth_ = noise_ = highWidth_ = 0;
        peak_ = .004;
        dcReal_ = dcImag_ = 0;
    }

    void push(double real, double imag, int64_t tick, int offsetComplex, PulseBatch& out) {
        if (rational_) {
            std::complex<float> sample;
            if (!rational_->push({float(real), float(imag)}, sample)) return;
            real = sample.real();
            imag = sample.imag();
            // One exact source-rate/output-rate period per envelope tick. Publish the
            // containing original IQ offset, but do not round pulse widths to that grid.
            tick = ++envelopeTick_;
        } else {
            if (!filter_->push(real, imag)) return;
            real = filter_->real;
            imag = filter_->imag;
        }
        // Slow complex mean removal on the common envelope grid. Freeze the estimate
        // during high pulses so even a carrier exactly at center remains detectable.
        if (!level_) {
            constexpr double alpha = 1.0 / 8192; // ~32 ms at 256 kHz
            dcReal_ += (real - dcReal_) * alpha;
            dcImag_ += (imag - dcImag_) * alpha;
        }
        const double magnitude = std::hypot(real - dcReal_, imag - dcImag_);
        smooth_ += (magnitude - smooth_) * .45;
        peak_ = std::max(smooth_, noise_ + (peak_ - noise_) *
                         (!level_ && tick - edge_ > rate_ / 100 ? .9998 : .99999));
        // Keep a small absolute guard against quantization/noise chatter. The actual
        // threshold follows measured noise and peak, not receiver bit depth or gain.
        const double range = std::max(.004, peak_ - noise_);
        const double threshold = std::max(noise_ * (level_ ? 1.5 : 2.0),
                                          noise_ + range * (level_ ? .25 : .45));
        const bool newLevel = smooth_ > threshold;
        noise_ += (smooth_ - noise_) * (smooth_ < noise_ ? .02 : .001);
        if (newLevel != level_ && tick - edge_ >= minEdgeTicks_) {
            const double us = (tick - edge_) * 1e6 / rate_;
            if (level_) {
                highWidth_ = us;
                haveHigh_ = true;
                out.emit(0, highWidth_, 0, offsetComplex);
                nextThreshold_ = 0;
            } else if (haveHigh_) {
                out.emit(1, highWidth_, us, offsetComplex);
            }
            edge_ = tick;
            level_ = newLevel;
        }
        if (!level_ && haveHigh_ && nextThreshold_ < int(thresholds.size())) {
            const double us = (tick - edge_) * 1e6 / rate_;
            if (us >= thresholds[nextThreshold_]) {
                do {
                    ++nextThreshold_;
                } while (nextThreshold_ < int(thresholds.size()) && us >= thresholds[nextThreshold_]);
                out.emit(2, highWidth_, us, offsetComplex);
            }
        }
    }
};

}  // namespace sdr::ism_detail
