// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once

#include "ism_envelope.h"

namespace sdr::ism_detail {

// Integer decimation to 500/512 kS/s. Quantized discriminator phase between
// consecutive filtered samples; the reserved value means no observed carrier.
// Retain two-channel transfer capacity for the existing JNI ABI, but only
// the tuned channel is produced. No automatic meter side-channel.
inline constexpr int kFskChannels = 2;
inline constexpr int kFskSamples = kMaxComplex / 2;
inline constexpr int16_t kFskIdle = INT16_MIN;
inline constexpr int fskStride(uint32_t rate) { return int(input_rates::fskStride(rate)); }
inline constexpr int fskTaps(uint32_t rate) { return 16 * fskStride(rate) + 1; }

struct FskBatch {
    std::array<std::array<int16_t, kFskSamples>, kFskChannels> values{};
    std::array<int64_t, kFskChannels> centers{};
    int channels = 0, count = 0, firstOffset = 0, stride = 0;
    void copyTo(FskBatch& dest) const {
        dest.channels = channels;
        dest.count = count;
        dest.firstOffset = firstOffset;
        dest.stride = stride;
        dest.centers = centers;
        for (int c = 0; c < channels; ++c)
            std::copy_n(values[c].begin(), count, dest.values[c].begin());
    }
};

class FskBank {
    using Complex = std::complex<float>;
    struct Channel {
        const int64_t hz;
        rate_conversion::Converter<Complex> filter;
        Complex previous{};
        uint32_t startup = 0, below = 0;
        float smooth = 0, noise = 1e-7f;
        bool active = false, havePrevious = false;
        Channel(uint32_t rate, int64_t center)
            : hz(center),
              filter(rate_conversion::hamming(rate, rate / fskStride(rate),
                                              fskTaps(rate), 165000)) {}
        void reset() {
            previous = {};
            startup = below = 0;
            smooth = 0; noise = 1e-7f;
            active = havePrevious = false;
            filter.reset();
        }
        bool push(Complex value, int16_t& phase) {
            Complex result{};
            if (!filter.push(value, result)) return false;
            const float power = std::norm(result);
            smooth += .125f * (power - smooth);
            phase = kFskIdle;
            // Short acquisition estimator; never combine a partial startup
            // transmission with later frames. Once ready, track only idle noise.
            if (startup < 256) {
                ++startup;
                if (startup > 32) noise += (smooth - noise) / float(startup - 32);
            } else {
                const float high = std::max(1e-7f, noise * 8);
                const float low = std::max(5e-8f, noise * 4);
                if (active) {
                    if (smooth < low) {
                        if (++below >= 32) { active = false; below = 0; }
                    } else below = 0;
                } else {
                    if (smooth > high) { active = true; below = 0; }
                    else noise += (smooth - noise) * (smooth < noise ? .02f : .001f);
                }
                if (active && havePrevious) {
                    const auto d = result * std::conj(previous);
                    phase = int16_t(std::lround(std::atan2(d.imag(), d.real()) * (32767.0 / pi)));
                }
            }
            previous = result;
            havePrevious = true;
            return true;
        }
    };
    const uint32_t rate_;
    const float alpha_;
    Channel channel_;
    Complex dc_{};
    bool haveDc_ = false;

public:
    FskBank(uint32_t rate, int64_t center, int /* usableBandwidth */)
        : rate_(rate), alpha_(1.f / (rate * .032f)), channel_(rate, center) {}
    void reset() {
        haveDc_ = false; dc_ = {};
        channel_.reset();
    }
    void begin(FskBatch& batch) const {
        batch.count = 0; batch.firstOffset = 0;
        batch.channels = 1; batch.stride = fskStride(rate_);
        batch.centers = {channel_.hz, 0};
    }
    void push(Complex sample, int offset, FskBatch& batch) {
        if (!haveDc_) { dc_ = sample; haveDc_ = true; }
        dc_ += (sample - dc_) * alpha_;
        const auto clean = sample - dc_;
        int16_t phase{};
        if (!channel_.push(clean, phase)) return;
        if (!batch.count) batch.firstOffset = offset;
        batch.values[0][batch.count] = phase;
        ++batch.count;
    }
};
}  // namespace sdr::ism_detail
