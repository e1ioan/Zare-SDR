// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once

#include "../../../../../native/common/complex_rate_converter.h"
#include "../../../../../native/common/input_rates.h"

#include <algorithm>
#include <array>
#include <cmath>
#include <cstdint>
#include <memory>
#include <vector>
#include "ais_msk_recovery.h"

namespace sdr::ais_detail {
inline constexpr int kMaxComplex = 16384;
inline constexpr int kLevelsPerChannel = kMaxComplex / 32;

inline bool acceptsRate(uint32_t rate) {
    return input_rates::accepts(rate) && rate % 128000 == 0 &&
        input_rates::blockLimit(rate) == kMaxComplex;
}

inline bool acceptsCenter(int64_t center) {
    return center >= 161990000 && center <= 162010000;
}

inline bool accepts(uint32_t rate, int64_t center) {
    return acceptsRate(rate) && acceptsCenter(center);
}

inline bool acceptsPool(uint32_t rate, int64_t center) {
    return input_rates::accepts(rate) && acceptsCenter(center);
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
struct Channel {
    Fir filter{129,12000,128000,4};
    MskRecovery recovery;
    double cosine,sine,oscR=1,oscI=0,previousR=0,previousI=0;
    int ticks=0,count=0;
    bool previous=false;
    std::array<uint8_t, kLevelsPerChannel> levels{};
    std::array<int32_t, kLevelsPerChannel> offsets{};
    explicit Channel(int64_t offset) {
        double angle=-2*pi*offset/128000;
        cosine=std::cos(angle);sine=std::sin(angle);
    }
    void reset() {
        filter.reset();
        oscR = 1;
        oscI = previousR = previousI = 0;
        ticks = count = 0;
        previous = false;
        recovery.reset();
    }
    void push(double r,double i,int sample,int64_t global) {
        double real=r*oscR-i*oscI,imag=i*oscR+r*oscI;
        double nr=oscR*cosine-oscI*sine;
        oscI=oscI*cosine+oscR*sine;oscR=nr;
        if(++ticks==4096) {
            double norm=std::hypot(oscR,oscI);oscR/=norm;oscI/=norm;ticks=0;
        }
        if(!filter.push(real,imag))return;
        double x=filter.real,y=filter.imag;
        if(previous) {
            double fm=std::atan2(y*previousR-x*previousI,x*previousR+y*previousI);
            levels[count]=fm>=0;recovery.hint(fm>=0);offsets[count]=sample;count++;
        }
        if(previous)recovery.push(x,y,global);
        previousR=x;previousI=y;previous=true;
    }
};
struct Bank {
    std::unique_ptr<rate_conversion::Converter<std::complex<float>>> rational;
    Fir coarse;
    std::array<Channel, 2> channels;
    uint64_t blockFirst=0,nextInput=0;

    Bank(int rate, int64_t center)
        : Bank(input_rates::branchInput(rate, 128000), center, rate) {}

private:
    Bank(int rate, int64_t center, uint32_t originalRate)
        : rational(!input_rates::integerDecimable(originalRate, 128000) ? std::make_unique<rate_conversion::Converter<std::complex<float>>>(
                  rate_conversion::coarse256(originalRate, rate_conversion::Grid::Floor)) : nullptr),
          coarse(32 * (rate / 128000) + 1, 48000, rate, rate / 128000),
          channels{Channel(161975000 - center), Channel(162025000 - center)} {
            const double delay = rational ? std::ceil(24.0*originalRate/256000)+originalRate*160.0/256000
                : originalRate*80.0/128000;
            for(auto& channel:channels)channel.recovery.configure(originalRate,delay);
        }

public:
    void reset() {
        if (rational) rational->reset();
        coarse.reset();
        blockFirst=nextInput=0;
        for (auto& channel : channels) channel.reset();
    }

    void beginBlock(uint64_t first=UINT64_MAX) {
        blockFirst=first==UINT64_MAX?nextInput:first;
        for(auto& channel:channels){channel.count=0;channel.recovery.beginBlock();}
    }
    void finishRecovery(){for(auto& channel:channels){channel.recovery.beginBlock();channel.recovery.finish();}}

    void push(double real, double imag, int offsetComplex) {
        const auto global=blockFirst+offsetComplex;nextInput=global+1;
        if (rational) {
            std::complex<float> sample;
            if (!rational->push({float(real), float(imag)}, sample)) return;
            real = sample.real();
            imag = sample.imag();
        }
        if (coarse.push(real, imag))
            for (auto& channel : channels) channel.push(coarse.real, coarse.imag, offsetComplex,int64_t(global));
    }
};
}  // namespace sdr::ais_detail
