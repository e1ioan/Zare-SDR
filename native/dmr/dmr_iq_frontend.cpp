// SPDX-License-Identifier: GPL-3.0-or-later
#include "dmr_iq_frontend.h"
#include "dmr_dc_offset.h"
#include "../common/iq_normalization.h"
#include "../common/input_rates.h"
#include <algorithm>
#include <cmath>
#include <vector>
#include <stdexcept>
namespace zare {
namespace {
constexpr double pi=3.14159265358979323846;
constexpr uint64_t maxClock=uint64_t(INT64_MAX);
bool validBlock(const uint8_t* iq,size_t bytes,uint64_t first) {
    return iq && bytes>0 && bytes%2==0 && bytes<=DmrIqFrontend::MaxComplex*2 && first<=maxClock-bytes/2;
}
template<class T> class Fir {
    sdr::rate_conversion::Converter<T> converter_;
public:
    Fir(int length, double cutoff, double rate, int factor)
        : converter_(sdr::rate_conversion::blackman(
              uint32_t(rate), uint32_t(rate) / factor, length, cutoff)) {}
    void reset() { converter_.reset(); }
    bool push(T value, T& result) { return converter_.push(value, result); }
};

int coarseDelay(int rate) {
    return int((24ULL * rate + sdr::input_rates::channelRate - 1) / sdr::input_rates::channelRate);
}
}
void DmrIqSource::validate() const {
    if(sourceId.empty() || sourceId.size()>128 || segmentId.empty() || segmentId.size()>128 ||
       !sdr::input_rates::accepts(sampleRate) || centerHz<=0 || channelHz<=0)
        throw std::invalid_argument("DMR IQ needs source/segment, a supported rate and positive frequencies");
    // Both positive signed operands make the difference representable.
    int64_t offset=channelHz-centerHz;
    if(offset < -sampleRate/2+8000 || offset > sampleRate/2-8000)
        throw std::invalid_argument("DMR channel outside IQ usable passband");
}
class DmrIqFrontend::Impl {
public:
    int rate;
    const bool dcInChannel;
    DmrDcOffset dcOffset;
    uint64_t origin=0,next=0, input64=0, nextUp=0;
    std::complex<float> oscillator{1,0},step,previous{};
    unsigned oscillatorTick=0;
    bool havePrevious=false;
    sdr::rate_conversion::Converter<std::complex<float>> coarse;
    Fir<std::complex<float>> intermediate, channel;
    // Rational 3/4 polyphase resampler: h at 192kHz; 65 samples of 64k history.
    std::array<float,193> taps{};
    std::array<float,65> history{};
    size_t write=0;
    explicit Impl(const DmrIqSource& s):rate(s.sampleRate),
        dcInChannel(std::abs(s.channelHz - s.centerHz) <= 8000), dcOffset(rate),
        coarse(sdr::rate_conversion::coarse256(s.sampleRate, sdr::rate_conversion::Grid::Floor)),
        intermediate(129,12000,256000,4),channel(129,6500,64000,1) {
        double angle=-2*pi*double(s.channelHz-s.centerHz)/rate;
        step={float(std::cos(angle)),float(std::sin(angle))};
        double sum=0;
        for(int i=0;i<193;++i) {
            double x=i-96;
            double sinc=x==0 ? 18000.0/192000 : std::sin(2*pi*9000*x/192000)/(pi*x);
            double window=0.42-0.5*std::cos(2*pi*i/192)+0.08*std::cos(4*pi*i/192);
            taps[i]=float(sinc*window);sum+=taps[i];
        }
        for(auto& t:taps)t=float(t*3/sum);
    }
    // Allocated with the frontend, never on an IQ lease. Raw plugin input is
    // conversion only; all DSP runs in processCf32's single Float kernel.
    std::array<std::complex<float>, DmrIqFrontend::MaxComplex> normalized{};
    DmrDiscriminatorBlock process(const std::complex<float>* iq, size_t count, uint64_t first);
};

std::optional<DmrIqPosition> dmrIqPosition(int rate, uint64_t origin, uint64_t ordinal) {
    // The only non-third term is the constant group-delay bias. Express it in
    // 48ths and round the positive lag to the nearest third once. Split the
    // large ordinal before multiplication and never scale the absolute origin.
    if (!sdr::input_rates::accepts(rate) || origin > maxClock)
        throw std::invalid_argument("Invalid DMR coordinate clock");
    constexpr int64_t coarse = sdr::input_rates::channelRate, output = 48000;
    const uint64_t seconds = ordinal / output;
    if (seconds > maxClock / uint32_t(rate)) throw std::overflow_error("DMR IQ coordinate overflow");
    const int64_t partial = int64_t(ordinal % output) * rate * (3 * coarse / output)
                        - 3 * (int64_t(coarseDelay(rate)) + 1) * coarse - 3LL * 446 * rate;
    const auto floorDiv = [](int64_t n, int64_t d) {return n / d - (n % d < 0);};
    const auto thirds = floorDiv(partial + coarse / 2 - 1, coarse);
    const auto delta = floorDiv(thirds, 3);
    auto whole = seconds * uint32_t(rate);
    if (delta < 0 && whole < uint64_t(-delta)) return {};
    whole += delta;
    if (whole > maxClock - origin) throw std::overflow_error("DMR IQ coordinate overflow");
    return DmrIqPosition{origin + whole, unsigned(thirds - 3 * delta)};
}
DmrIqFrontend::DmrIqFrontend(const DmrIqSource& s) {s.validate();impl=std::make_unique<Impl>(s);}
DmrIqFrontend::~DmrIqFrontend()=default;
void DmrIqFrontend::reset(uint64_t first) {
    if(first>maxClock)throw std::invalid_argument("DMR IQ negative/out-of-range source coordinate");
    auto& p=*impl;p.origin=p.next=first;p.input64=p.nextUp=0;
    p.oscillator={1,0};p.oscillatorTick=0;p.previous={};p.havePrevious=false;
    p.dcOffset.reset();
    p.coarse.reset();
    p.intermediate.reset();p.channel.reset();p.history.fill(0);p.write=0;
}
DmrIqPosition DmrIqFrontend::position(uint64_t sample) const {
    if(sample>=impl->nextUp/4)throw std::invalid_argument("DMR coordinate has not been produced");
    auto pos=dmrIqPosition(impl->rate, impl->origin, sample);
    if(!pos)throw std::invalid_argument("DMR coordinate before real source duration");
    return *pos;
}
DmrDiscriminatorBlock DmrIqFrontend::process(const uint8_t* iq,size_t bytes,uint64_t first) {
    if(!validBlock(iq,bytes,first))throw std::invalid_argument("DMR CU8 block must contain 1..16384 complete complex samples");
    for(size_t i=0;i<bytes/2;++i)
        impl->normalized[i]={sdr::iq_input::cu8(iq[2*i]), sdr::iq_input::cu8(iq[2*i+1])};
    return processCf32(impl->normalized.data(),bytes/2,first);
}
DmrDiscriminatorBlock DmrIqFrontend::processCf32(const std::complex<float>* iq,
                                                 size_t count, uint64_t first) {
    if (!iq || !count || count > MaxComplex || first > maxClock - count)
        throw std::invalid_argument("Invalid DMR CF32 block");
    return impl->process(iq, count, first);
}
DmrDiscriminatorBlock DmrIqFrontend::Impl::process(const std::complex<float>* iq, size_t count, uint64_t first) {
    auto& p = *this;
    if(first!=p.next)throw std::invalid_argument("DMR IQ gap requires reset before processing");
    DmrDiscriminatorBlock out;
    for(size_t i=0;i<count;++i) {
        std::complex<float> z=iq[i], a,b,c;
        if (p.dcInChannel) z = p.dcOffset.process(z);
        z*=p.oscillator;p.oscillator*=p.step;
        if(++p.oscillatorTick==4096) {p.oscillator/=std::abs(p.oscillator);p.oscillatorTick=0;}
        const bool coarseReady = p.coarse.push(z,a);
        if(!coarseReady || !p.intermediate.push(a,b) || !p.channel.push(b,c))continue;
        float fm=0;
        if(p.havePrevious && std::norm(c)>1e-12f && std::norm(p.previous)>1e-12f) {
            auto delta=c*std::conj(p.previous);
            fm=std::atan2(delta.imag(),delta.real())*float(64000.0/(2*pi)*32768/4000);
        }
        p.previous=c;p.havePrevious=true;
        p.history[p.write]=fm;p.write=(p.write+1)%p.history.size();
        while(p.nextUp/3==p.input64) {
            unsigned phase=unsigned(p.nextUp%3);float value=0;
            for(size_t k=0;phase+3*k<p.taps.size();++k)
                value+=p.history[(p.write+p.history.size()-1-k)%p.history.size()]*p.taps[phase+3*k];
            uint64_t ordinal=p.nextUp/4;
            if(dmrIqPosition(p.rate, p.origin, ordinal)) {
                if(out.count==out.Capacity)throw std::logic_error("DMR frontend output bound exceeded");
                if(out.count==0)out.first=ordinal;
                out.pcm[out.count++]=(int16_t)std::clamp(value,-32760.0f,32760.0f);
            }
            p.nextUp+=4;
        }
        ++p.input64;
    }
    p.next=first+count;return out;
}
}
