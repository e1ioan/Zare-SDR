#pragma once
#include "../../../../native/common/iq_normalization.h"
#include "am_coarse.h"

namespace sdr {
// Narrow FM at fixed 64 kHz PCM. No playback gain/clock compensation here.
// Coarse anti-alias stages: IQ -> 256 kHz -> 64 kHz; then selectable channel
// filter, polar discriminator, 3.5 kHz audio LPF and 20 Hz DC blocker. Flat audio
// (no forced de-emphasis) preserves 1200–2300 Hz tones for future decoders.
class NfmDemodulator {
    int inputRate,bandwidth;
    AmCoarse coarse;
    FirDecimator<std::complex<float>> ifFilter,narrow;
    FirDecimator<float> audio;
    std::complex<float> oscillator{1,0},step{1,0},previous{};
    double offset=0,target=0;
    int oscillatorTicks=0,slewTicks=0,hold=0;
    bool havePrevious=false,snapNext=false,open=true,keepMixerPhase=false;
    float last=0,dc=0,threshold=-120,gate=1;
    double power=0,thresholdPower=0;
    const double powerAlpha=1-std::exp(-1.0/(64000*0.01));
    const float dcPole=float(std::exp(-2*PI*20/64000));
    void setStep() {double angle=-2*PI*offset/inputRate;step={float(std::cos(angle)),float(std::sin(angle))};}
    void measure(const std::complex<float>& z) {
        power+=powerAlpha*(std::norm(z)-power);
        if(threshold<=-119) {open=true;hold=9600;return;}
        if(power>=thresholdPower) {open=true;hold=9600;}
        else if(power<thresholdPower*0.5) {
            if(hold>0) --hold;
            else open=false;
        } else if(hold>0) --hold;
    }
    static int checkedRate(int rate, bool /*native*/) {
        if (input_rates::accepts(rate)) return rate;
        throw std::invalid_argument("Unsupported NFM input rate");
    }
    bool tuneOffset(double hz, bool resetOnJump) {
        if(!std::isfinite(hz) || std::abs(hz)>inputRate/2.0-bandwidth/2.0) throw std::invalid_argument("NFM channel outside usable passband");
        if(!resetOnJump && hz!=target) keepMixerPhase=true;
        if(snapNext || std::abs(hz-offset)>5000) {
            const bool restart=snapNext || resetOnJump;
            snapNext=false;offset=target=hz;setStep();slewTicks=0;
            if(restart) reset();
            return restart;
        }
        target=hz;return false;
    }
public:
    enum class Rates { Legacy, Native };
    NfmDemodulator(int rate,int width):NfmDemodulator(rate,width,Rates::Legacy) {}
    NfmDemodulator(int rate,int width,Rates rates)
        :inputRate(checkedRate(rate,rates==Rates::Native)),bandwidth(width),
        coarse(inputRate),
        ifFilter(129,24000,256000,4),narrow(257,width/2.0,64000,1),audio(129,3500,64000,1) {
        if(width!=12500 && width!=25000) throw std::invalid_argument("NFM bandwidth must be 12.5 or 25 kHz");
    }
    void setSquelch(float db) {
        if(!std::isfinite(db) || (db!=-120 && (db< -100 || db> -20))) throw std::invalid_argument("Invalid NFM squelch");
        if(db==threshold) return;
        threshold=db;thresholdPower=std::pow(10.0,db/10.0);
        if(db<=-119) open=true;
        else {open=power>=thresholdPower;hold=open?9600:0;}
    }
    float levelDbfs() const {return float(10*std::log10(std::max(power,1e-14)));}
    bool squelchOpen() const {return open;}
    void reset() {
        coarse.reset();ifFilter.reset();narrow.reset();audio.reset();
        previous={};havePrevious=false;last=dc=0;power=0;hold=0;
        open=threshold<=-119;gate=open?1.f:0.f;
    }
    void resetMixerPhase() {oscillator={1,0};oscillatorTicks=0;}
    void discontinuity() {reset();snapNext=true;keepMixerPhase=false;}
    bool tune(double hz) {return tuneOffset(hz,true);}
    void tuneContinuous(double hz) {tuneOffset(hz,false);}
    bool push(std::complex<float> sample, float& value) {
        std::complex<float> wide,low,z;
        if(offset!=target && ++slewTicks>=64) {
            slewTicks=0;const double limit=1e6*64/inputRate;
            offset+=std::clamp(target-offset,-limit,limit);setStep();
        }
        if(offset!=0 || target!=0 || keepMixerPhase) {
            sample*=oscillator;oscillator*=step;
            if(++oscillatorTicks==4096) {oscillator/=std::abs(oscillator);oscillatorTicks=0;}
        }
        if(!coarse.push(sample,wide) || !ifFilter.push(wide,low) || !narrow.push(low,z)) return false;
        measure(z);
        float fm=0;
        if(havePrevious && std::norm(z)>1e-14f && std::norm(previous)>1e-14f) {
            const auto delta=z*std::conj(previous);
            const double deviation=bandwidth==12500?2500:5000;
            fm=std::atan2(delta.imag(),delta.real())*float(64000/(2*PI*deviation));
        }
        previous=z;havePrevious=true;
        float filtered=0;audio.push(fm,filtered);
        dc=filtered-last+dcPole*dc;last=filtered;
        value=dc;
        return true;
    }
    void process(const uint8_t* iq,int bytes,std::vector<float>& out) {
        if(bytes<0 || bytes%2) throw std::invalid_argument("Incomplete CU8 pair");
        out.clear();
        for(int i=0;i<bytes;i+=2) {
            const std::complex<float> sample{iq_input::cu8(iq[i]),iq_input::cu8(iq[i+1])};
            float value;
            if(push(sample,value)) out.push_back(value);
        }
    }
    // Playback-only gate, after any future fixed-rate recorder/decoder branch.
    // process() output itself remains unsquelched and fragmentation invariant.
    float playbackSample(float sample) {
        const float desired=open?1.f:0.f;
        gate+=std::clamp(desired-gate,-1.f/320,1.f/320);
        return sample*gate;
    }
    void applyPlaybackSquelch(std::vector<float>& pcm) {
        for(auto& sample:pcm) sample=playbackSample(sample);
    }
};
}
