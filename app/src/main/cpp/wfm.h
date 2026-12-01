#pragma once
#include "../../../../native/common/iq_normalization.h"
#include <algorithm>
#include <cmath>
#include <complex>
#include <cstdint>
#include <stdexcept>
#include <optional>
#include <memory>
#include "../../../../native/common/complex_rate_converter.h"
#include "../../../../native/common/input_rates.h"
#include <vector>

namespace sdr {
constexpr double PI = 3.14159265358979323846;
// Streaming FIR: mirrored history provides a contiguous dot product. State is
// retained across arbitrary acquisition blocks; output only at decimation ticks.
template<typename T> class FirDecimator {
    std::vector<float> taps;
    std::vector<T> history;
    int write=0, phase=0, factor;
public:
    FirDecimator(int length, double cutoff, double rate, int decimation):
        taps(length),history(2*length),factor(decimation) {
        double sum=0;
        for(int i=0;i<length;++i) {
            double x=i-(length-1)*0.5;
            double sinc=x==0 ? 2*cutoff/rate : std::sin(2*PI*cutoff*x/rate)/(PI*x);
            double window=0.42-0.5*std::cos(2*PI*i/(length-1))+0.08*std::cos(4*PI*i/(length-1));
            taps[i]=float(sinc*window); sum+=taps[i];
        }
        for(auto& t:taps)t=float(t/sum);
    }
    void reset() { std::fill(history.begin(),history.end(),T{}); write=0; phase=0; }
    bool push(T value,T& result) {
        const int n=int(taps.size());
        history[write]=history[write+n]=value;
        write=(write+1)%n;
        if(++phase<factor)return false;
        phase=0; result=T{};
        for(int k=0;k<n;++k)result+=history[write+k]*taps[k];
        return true;
    }
};

// Mono broadcast FM: complex channel filtering -> 256 kHz discriminator ->
// 15 kHz audio LPF /4 -> 64 kHz PCM -> 50 us de-emphasis + 20 Hz DC blocker.
// The output is independent of the phone's playback clock and volume.
class WfmDemodulator {
    // Channel tuning (rev 0.9.1): small steps (drag) slew the NCO so the mistuning
    // DC in the discriminator ramps instead of stepping; large jumps snap, reset
    // filter state and report a discontinuity so the caller dips the audio.
    static constexpr double SNAP_HZ=50000;
    static constexpr double SLEW_HZ_PER_S=10e6;   // 50 kHz in 5 ms
    static constexpr int SLEW_TICK=64;            // NCO step update interval, samples
    int inputRate; double offset=0, target=0;
    bool snapNext=false;
    int slewTicks=0;
    std::complex<float> oscillator{1,0}, step{1,0};
    int oscillatorTicks=0;
    rate_conversion::Converter<std::complex<float>> channel;
    float channelPower = 0;
    rate_conversion::Converter<float> audio;
    std::complex<float> previous{};
    bool havePrevious=false;
    float deemphasis=0, lastInput=0, dc=0;
    const float deAlpha=float(1-std::exp(-1.0/(64000*50e-6)));
    const float dcPole=float(std::exp(-2*PI*20/64000));
    static int checkedRate(int rate) {
        if (input_rates::accepts(rate)) return rate;
        throw std::invalid_argument("Unsupported WFM sample rate");
    }
    void setStep(double hz) {
        const double angle=-2*PI*hz/inputRate;
        step={float(std::cos(angle)),float(std::sin(angle))};
    }
public:
    explicit WfmDemodulator(int rate):inputRate(checkedRate(rate)),
        channel(rate_conversion::coarse256(inputRate, rate_conversion::Grid::Floor)),
        audio(rate_conversion::blackman(256000, 64000, 257, 15000)) {}
    double currentOffset()const { return offset; }
    /** Clears all filter/discriminator state; the next tune() snaps. Used after hardware retunes. */
    void discontinuity() { reset(); snapNext=true; }
    void reset() {
        channel.reset();
        audio.reset();
        previous={}; havePrevious=false; deemphasis=lastInput=dc=channelPower=0;
    }
    /** Returns true when the change was applied as a discontinuity (snap). */
    bool tune(double hz) {
        if(!std::isfinite(hz) || std::abs(hz)>inputRate/2.0-100000) throw std::invalid_argument("WFM channel outside usable passband");
        if(snapNext) {
            snapNext=false; offset=target=hz; setStep(hz); slewTicks=0; return true;
        }
        if(hz==target)return false;
        if(std::abs(hz-offset)>SNAP_HZ) {
            offset=target=hz; setStep(hz); slewTicks=0; reset(); return true;
        }
        target=hz; return false;
    }
    void resetMixerPhase() { oscillator = {1, 0}; oscillatorTicks = 0; }
    float levelDbfs() const { return 10 * std::log10(std::max(channelPower, 1e-14f)); }

    // MPX is a separate output tick before any audio-only filtering or de-emphasis.
    bool push(std::complex<float> sample, float& pcm, float& mpx, bool& hasMpx) {
        hasMpx = false;
        if(offset!=target && ++slewTicks>=SLEW_TICK) {
            slewTicks=0;
            const double limit=SLEW_HZ_PER_S*SLEW_TICK/inputRate;
            offset+=std::clamp(target-offset,-limit,limit);
            setStep(offset);
        }
        if(offset!=0 || target!=0) {
            sample*=oscillator;oscillator*=step;
            if(++oscillatorTicks==4096) {oscillator/=std::abs(oscillator);oscillatorTicks=0;}
        }
        std::complex<float> z;
        const bool ready = channel.push(sample,z);
        if (!ready) return false;
        const float power = std::norm(z);
        channelPower += 0.0004f * (power - channelPower);
        float fm=0;
        if(havePrevious) {
            const auto delta=z*std::conj(previous);
            if(power>1e-12f && std::norm(previous)>1e-12f)
                fm=std::atan2(delta.imag(),delta.real())*float(256000/(2*PI*75000));
        }
        previous=z;havePrevious=true;
        mpx = fm;
        hasMpx = true;
        float low;
        if(!audio.push(fm,low))return false;
        deemphasis+=deAlpha*(low-deemphasis);
        dc=deemphasis-lastInput+dcPole*dc;lastInput=deemphasis;
        pcm = dc;
        return true;
    }

    void process(const uint8_t* iq,int bytes,std::vector<float>& output,std::vector<float>* mpx=nullptr) {
        if(mpx)mpx->clear();
        if(bytes<0 || bytes%2)throw std::invalid_argument("CU8 block must contain complete I/Q pairs");
        output.clear();
        for(int i=0;i<bytes;i+=2) {
            const std::complex<float> sample{iq_input::cu8(iq[i]),iq_input::cu8(iq[i+1])};
            float pcm, composite;
            bool hasMpx;
            if (push(sample, pcm, composite, hasMpx)) output.push_back(pcm);
            if (mpx && hasMpx) mpx->push_back(composite);
        }
    }
};
}
