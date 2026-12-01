#include "../app/src/main/cpp/fm_receiver.h"
#include <cassert>
#include <iostream>
#include <chrono>

std::vector<uint8_t> amSignal(int rate,double seconds,double tone=1000,double amp=60,double depth=0.5,double offset=0) {
    std::vector<uint8_t> iq(size_t(rate*seconds)*2);
    for(size_t i=0;i<iq.size()/2;++i) {
        const double envelope=amp*(1+depth*std::sin(2*sdr::PI*tone*i/rate));
        const double phase=2*sdr::PI*offset*i/rate;
        iq[2*i]=uint8_t(std::clamp(std::round(127.5+envelope*std::cos(phase)),0.,255.));
        iq[2*i+1]=uint8_t(std::clamp(std::round(127.5+envelope*std::sin(phase)),0.,255.));
    }return iq;
}
double amplitude(const std::vector<float>& pcm,double hz) {
    double re=0,im=0;size_t start=pcm.size()/2;
    for(size_t i=start;i<pcm.size();++i) {assert(std::isfinite(pcm[i]));re+=pcm[i]*std::cos(2*sdr::PI*hz*i/64000);im+=pcm[i]*std::sin(2*sdr::PI*hz*i/64000);}
    return 2*std::hypot(re,im)/(pcm.size()-start);
}
std::vector<float> decode(const std::vector<uint8_t>& iq,int rate,int width,int block,bool agc=true,int offset=0) {
    sdr::AmDemodulator demod(rate,width);demod.setAgc(agc);demod.tune(offset);
    std::vector<float> all,part;
    for(size_t i=0;i<iq.size();i+=block) {
        demod.process(iq.data()+i,int(std::min<size_t>(block,iq.size()-i)),part);
        all.insert(all.end(),part.begin(),part.end());
    }return all;
}
int main() {
    auto start=std::chrono::steady_clock::now();
    for(int rate:{1024000,2048000}) for(int width:{6000,10000,16000}) {
        auto iq=amSignal(rate,0.8);
        auto a=decode(iq,rate,width,32768),b=decode(iq,rate,width,274);
        assert(a==b && a.size()==51200);
        const double level=amplitude(a,1000);assert(level>0.22 && level<0.28);
        for(int i=0;i<3200;++i) assert(a[i]==0); // fixed-rate settling silence
        for(size_t i=3201;i<4000;++i) assert(std::abs(a[i]-a[i-1])<0.1);
        for(int offset:{-200000,200000}) {
            auto shifted=decode(amSignal(rate,0.8,1000,60,0.5,offset),rate,width,32768,true,offset);
            assert(std::abs(amplitude(shifted,1000)-level)<0.02);
        }
        auto weak=decode(amSignal(rate,1.2,1000,8),rate,width,32768);
        assert(std::abs(amplitude(weak,1000)-level)<0.03);
        auto fixed=decode(iq,rate,width,32768,false);
        assert(std::abs(amplitude(fixed,1000)-60/127.5)<0.04);
        auto carrier=decode(amSignal(rate,0.5,1000,60,0),rate,width,32768);
        assert(amplitude(carrier,1000)<0.002);
        sdr::ReceiverDsp dsp(rate);
        assert(dsp.configure(2,width,-20,true));
        assert(!dsp.configure(2,width,-20,false)); // AGC-only change preserves filter state
        std::vector<float> raw;
        auto weakIq=amSignal(rate,0.5,1000,8);
        dsp.process(weakIq.data(),int(weakIq.size()),raw);
        assert(!dsp.squelchOpen());auto playback=raw;dsp.applyPlaybackSquelch(playback);
        assert(amplitude(raw,1000)>0.02);for(size_t i=640;i<playback.size();++i)assert(playback[i]==0);
        dsp.discontinuity();assert(dsp.tune(200000));
        assert(dsp.configure(1,12500,-120));assert(dsp.configure(0,12500,-120));
        std::cout<<"AM "<<rate<<" width="<<width<<" tone="<<level<<"; fragments, offsets, AGC, carrier rejection, SQ/reset PASS\n";
    }
    // Wider RF/audio filter passes a 4 kHz tone which the 6 kHz preset rejects.
    auto high=amSignal(1024000,0.8,4000,60,0.3);
    auto narrow=decode(high,1024000,6000,32768),wide=decode(high,1024000,16000,32768);
    assert(amplitude(narrow,4000)<0.005 && amplitude(wide,4000)>0.1);
    std::cout<<"PASS: AM selectivity; seconds="<<std::chrono::duration<double>(std::chrono::steady_clock::now()-start).count()<<"\n";
}
