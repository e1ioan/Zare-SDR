#pragma once
#include "../../../../native/common/iq_normalization.h"
#include "am_coarse.h"

namespace sdr {
// Envelope AM -> fixed 64 kHz mono. Carrier removal, bounded automatic gain,
// channel-dependent audio LPF, and playback-only power squelch.
class AmDemodulator {
    int side;
    std::complex<float> sideOsc{1,0},sideStep{1,0};
    int sideTicks=0;
    int inputRate,width,ticks=0,slewTicks=0,hold=0,warmup=3520;
    AmCoarse coarse;
    FirDecimator<std::complex<float>> ifFilter,narrow;
    FirDecimator<float> audio;
    std::complex<float> oscillator{1,0},step{1,0};
    double offset=0,target=0,power=0,carrier=0;
    float gain=2,last=0,dc=0,threshold=-120,gate=1;
    double thresholdPower=0;
    bool agc=true,open=true,snapNext=false,keepMixerPhase=false;
    const double carrierAlpha=1-std::exp(-1.0/(64000*0.01));
    const float dcPole=float(std::exp(-2*PI*20/64000));
    void setStep() {const double angle=-2*PI*offset/inputRate;step={float(std::cos(angle)),float(std::sin(angle))};}
    static int checkedRate(int rate, bool /*native*/) {
        if (input_rates::accepts(rate)) return rate;
        throw std::invalid_argument("Unsupported AM input rate");
    }
    bool tuneOffset(double hz, bool resetOnJump) {
        if(!std::isfinite(hz) || std::abs(hz)>inputRate/2.0-width/2.0) throw std::invalid_argument("AM channel outside usable passband");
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
    AmDemodulator(int rate,int bandwidth,int sideband=0)
        :AmDemodulator(rate,bandwidth,sideband,Rates::Legacy) {}
    AmDemodulator(int rate,int bandwidth,int sideband,Rates rates):side(sideband),
        inputRate(checkedRate(rate,rates==Rates::Native)),width(bandwidth),
        coarse(inputRate),ifFilter(129,24000,256000,4),
        narrow(sideband?1025:257,sideband?(bandwidth-300)/2.0:bandwidth/2.0,64000,1),audio(129,sideband?bandwidth:std::min(5000.0,bandwidth*0.4),64000,1) {
        if(side!=0 && side!=1 && side!=-1) throw std::invalid_argument("Invalid sideband");
        const double angle=2*PI*side*(bandwidth+300)/2.0/64000;sideStep={float(std::cos(angle)),float(std::sin(angle))};
        if(side ? (width!=2400 && width!=2800 && width!=3200) : (width!=6000 && width!=10000 && width!=16000)) throw std::invalid_argument("Unsupported AM bandwidth");
    }
    void setAgc(bool enabled) {agc=enabled;}
    void setSquelch(float db) {
        if(!std::isfinite(db) || (db!=-120 && (db< -100 || db> -20))) throw std::invalid_argument("Invalid AM squelch");
        if(db==threshold) return;
        threshold=db;thresholdPower=std::pow(10.0,db/10.0);
        open=db<=-119 || power>=thresholdPower;hold=open?9600:0;
    }
    bool squelchOpen() const {return open;}
    float levelDbfs() const {return float(10*std::log10(std::max(power,1e-14)));}
    void reset() {
        coarse.reset();ifFilter.reset();narrow.reset();audio.reset();
        sideOsc={1,0};sideTicks=0;
        power=carrier=0;gain=2;last=dc=0;hold=0;warmup=3520;open=threshold<=-119;gate=open?1:0;
    }
    void resetMixerPhase() {oscillator={1,0};ticks=0;}
    void discontinuity() {reset();snapNext=true;keepMixerPhase=false;}
    bool tune(double hz) {return tuneOffset(hz,true);}
    // A live offset update changes the oscillator without restarting the PCM path.
    void tuneContinuous(double hz) {tuneOffset(hz,false);}
    // One CF32 input advances the native-rate clock. A true result carries raw PCM.
    bool push(std::complex<float> sample, float& value) {
        std::complex<float> wide,low,z;
        if(offset!=target && ++slewTicks>=64) {slewTicks=0;offset+=std::clamp(target-offset,-1e6*64/inputRate,1e6*64/inputRate);setStep();}
        // Keep the current rotation even after a live tune to zero offset.
        if(offset!=0 || target!=0 || keepMixerPhase) {
            sample*=oscillator;oscillator*=step;
            if(++ticks==4096) {oscillator/=std::abs(oscillator);ticks=0;}
        }
        if(!coarse.push(sample,wide) || !ifFilter.push(wide,low)) return false;
        if(side) low*=std::conj(sideOsc);
        narrow.push(low,z);
        if(side) {z*=sideOsc;sideOsc*=sideStep;if(++sideTicks==4096) {sideOsc/=std::abs(sideOsc);sideTicks=0;}}
        const double envelope=std::abs(z);
        carrier+=carrierAlpha*(envelope-carrier);
        power+=carrierAlpha*(std::norm(z)-power);
        if(threshold<=-119) {open=true;hold=9600;}
        else if(power>=thresholdPower) {open=true;hold=9600;}
        else if(power<thresholdPower*0.5) {if(hold>0)--hold;else open=false;}
        else if(hold>0)--hold;
        const float desired=agc?float(std::clamp((side?0.4:0.5)/std::max(side?std::sqrt(power):carrier,0.0005),0.1,1000.0)):2.f;
        // Fast gain reduction, slower recovery; no per-block gain jumps.
        gain+=(desired-gain)*(desired<gain?0.0077820617f:0.00007812195f); // 2/200 ms at 64 kHz
        float filtered=0;audio.push((side?z.real():float(envelope-carrier))*gain,filtered);
        dc=filtered-last+dcPole*dc;last=filtered;
        value=dc;
        // Let carrier removal/filters settle, then ramp in over 5 ms. Keep
        // every PCM sample (including zeros) so decoder timing stays fixed.
        if(warmup>320) {--warmup;value=0;}
        else if(warmup>0) {value*=float(320-warmup)/320;--warmup;}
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
    float playbackSample(float value) {
        const float desired=open?1.f:0.f;
        gate+=std::clamp(desired-gate,-1.f/320,1.f/320);
        return value*gate;
    }
    void applyPlaybackSquelch(std::vector<float>& pcm) {
        for(auto& value:pcm) value=playbackSample(value);
    }
};
}
