#pragma once
#include <optional>

#include <array>
#include "../../../../native/common/input_rates.h"
#include "../../../../native/common/complex_rate_converter.h"
#include <cmath>
#include <complex>
#include <cstdint>

namespace sdr::acars_detail {

inline constexpr double pi = 3.14159265358979323846;
inline const double carrierAlpha = 1 - std::exp(-2 * pi * 15 / 64000);
inline constexpr uint32_t kMaxChannels = 8;
inline constexpr uint32_t kMaxPcm = 1024;

// Two independent Double lanes retain scalar tap/sum order while allowing the
// qualified ARM64/x86_64 vector arithmetic used by the other native frontends.
using ComplexPair = double __attribute__((vector_size(16)));

struct Channel {
    int factor = 0;
    bool rational = false;
    rate_conversion::LinearDownsampler<ComplexPair> interpolation;
    int ticks=0;
    double oscillatorReal=1,oscillatorImag=0,cosine=1,sine=0,carrier=0;
    rate_conversion::BoxcarCascade<ComplexPair, 3, 80> coarse;
    rate_conversion::FixedConverter<ComplexPair, double, 129> filter;
    void reset(int rate, int64_t offset, const rate_conversion::Plan<double>& plan) {
        *this = Channel{};
        factor = input_rates::acarsFactor(rate);
        rational = !input_rates::integerDecimable(rate, 128000);
        coarse.reset(factor);
        filter.reset(plan);
        interpolation.reset(rate / factor, 64000);
        const double angle = -2 * pi * offset / rate;
        cosine = std::cos(angle);
        sine = std::sin(angle);
    }
    template<typename Sample>
    uint32_t process(const Sample* input, uint32_t count,
                     const rate_conversion::Plan<double>& plan, float* pcm) {
        uint32_t produced = 0;
        double oscillatorR=oscillatorReal,oscillatorI=oscillatorImag;
        int tick=ticks;
        for (uint32_t n = 0; n < count; ++n) {
            const auto value = input[n];
            const double r = value.real(), i = value.imag();
            double x = r * oscillatorR - i * oscillatorI;
            double y = r * oscillatorI + i * oscillatorR;
            double next=oscillatorR*cosine-oscillatorI*sine;
            oscillatorI=oscillatorI*cosine+oscillatorR*sine;oscillatorR=next;
            const bool rebase = ++tick == 4096;
            if (rebase) {
                double norm=std::hypot(oscillatorR,oscillatorI);
                oscillatorR/=norm;oscillatorI/=norm;tick=0;
            }
            ComplexPair selected{}, filtered{};
            if (!coarse.push(ComplexPair{x,y}, selected, rebase)) continue;
            if (!filter.push(plan, selected, filtered)) continue;
            if (rational && !interpolation.push(filtered, filtered)) continue;
            const double real = filtered[0], imag = filtered[1];
            double envelope=std::hypot(real,imag);
            carrier+=carrierAlpha*(envelope-carrier);
            pcm[produced++] = static_cast<float>(envelope-carrier);
        }
        oscillatorReal=oscillatorR;oscillatorImag=oscillatorI;
        ticks=tick;
        return produced;
    }
};

class ChannelBank {
    std::array<Channel, kMaxChannels> channels_;
    // Plans are built on ChannelBank construction, before worker attachment.
    // Profiles are immutable and shared only inside this bank. Reset/gap
    // work uses fixed-capacity streams and never allocates coefficient storage.
    static rate_conversion::Plan<double> plan(uint32_t input, uint32_t output) {
        auto spec = rate_conversion::blackman(input, output, 129, 6500);
        spec.order = rate_conversion::Order::NewestFirst;
        spec.sinc = rate_conversion::Sinc::NormalizedCutoff;
        return rate_conversion::Plan<double>(spec);
    }
    std::optional<rate_conversion::Plan<double>> activePlan_;
    uint32_t plannedRate_ = 0;
public:
    explicit ChannelBank(uint32_t rate = 0) { if (rate) prepare(rate); }
    void prepare(uint32_t rate) {
        if (plannedRate_ == rate) return;
        if (!input_rates::acarsRate(rate)) throw std::invalid_argument("Unsupported ACARS channel bank");
        const auto coarse = rate / input_rates::acarsFactor(rate);
        activePlan_.emplace(plan(coarse, input_rates::integerDecimable(rate, 128000) ? 64000 : coarse));
        plannedRate_ = rate;
    }
    ChannelBank(const ChannelBank&) = delete;
    ChannelBank& operator=(const ChannelBank&) = delete;
    void reset(uint32_t rate, int64_t center, const int64_t* frequencies, uint32_t count) {
        if (count > kMaxChannels) throw std::invalid_argument("Too many ACARS channels");
        prepare(rate);
        const auto& profile = *activePlan_;
        for (uint32_t c = 0; c < count; ++c) channels_[c].reset(rate, frequencies[c] - center, profile);
    }

    template<typename Sample>
    uint32_t process(uint32_t channel, const Sample* input, uint32_t count, float* pcm) {
        return channels_[channel].process(input, count,
            *activePlan_, pcm);
    }
};

}  // namespace sdr::acars_detail
