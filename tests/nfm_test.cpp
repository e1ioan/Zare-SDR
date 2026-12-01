#include "../app/src/main/cpp/fm_receiver.h"
#include <cassert>
#include <iostream>
#include <chrono>
#include <random>

std::vector<uint8_t> signal(int rate,double seconds,double tone,double deviation,double offset=0,double amplitude=80) {
    std::vector<uint8_t> iq(size_t(rate*seconds)*2);double phase=0;
    for(size_t i=0;i<iq.size()/2;++i) {
        phase=std::remainder(phase+2*sdr::PI*(offset+deviation*std::sin(2*sdr::PI*tone*i/rate))/rate,2*sdr::PI);
        iq[2*i]=uint8_t(std::clamp(std::round(127.5+amplitude*std::cos(phase)),0.,255.));
        iq[2*i+1]=uint8_t(std::clamp(std::round(127.5+amplitude*std::sin(phase)),0.,255.));
    }return iq;
}
double amplitude(const std::vector<float>& pcm,double hz) {
    double re=0,im=0;size_t start=pcm.size()/3;
    for(size_t i=start;i<pcm.size();++i) {assert(std::isfinite(pcm[i]));re+=pcm[i]*std::cos(2*sdr::PI*hz*i/64000);im+=pcm[i]*std::sin(2*sdr::PI*hz*i/64000);}
    return 2*std::hypot(re,im)/(pcm.size()-start);
}
std::vector<float> decode(const std::vector<uint8_t>& iq,int rate,int width,int block,int offset=0) {
    sdr::NfmDemodulator demod(rate,width);demod.tune(offset);
    std::vector<float> all,part;
    for(size_t i=0;i<iq.size();i+=block) {
        demod.process(iq.data()+i,int(std::min<size_t>(block,iq.size()-i)),part);
        all.insert(all.end(),part.begin(),part.end());
    }return all;
}
int main() {
    auto start=std::chrono::steady_clock::now();
    for(int rate:{1024000,2048000}) for(int width:{12500,25000}) {
        const double deviation=width==12500?2000:4000;
        auto iq=signal(rate,0.4,1000,deviation);
        auto a=decode(iq,rate,width,32768),b=decode(iq,rate,width,274);
        assert(a==b && a.size()==size_t(64000*0.4));
        double gain=amplitude(a,1000);assert(gain>0.77 && gain<0.83);
        for(int offset:{-200000,200000}) {
            auto shifted=decode(signal(rate,0.3,1000,deviation,offset),rate,width,16384,offset);
            assert(std::abs(amplitude(shifted,1000)-gain)<0.02);
        }
        for(double hz:{1200.,2300.}) {
            auto tones=decode(signal(rate,0.25,hz,deviation),rate,width,32768);
            assert(std::abs(amplitude(tones,hz)-0.8)<0.05);
        }
        auto high=decode(signal(rate,0.3,8000,500),rate,width,32768);
        assert(amplitude(high,8000)<0.005); // audio alias/ultrasonic rejection
        sdr::NfmDemodulator demod(rate,width);demod.setSquelch(-30);
        std::vector<float> pcm;
        auto carrier=signal(rate,0.25,1000,deviation);
        demod.process(carrier.data(),int(carrier.size()),pcm);
        assert(demod.squelchOpen());assert(std::abs(demod.levelDbfs()+4.05)<0.5);
        auto raw=pcm;demod.applyPlaybackSquelch(pcm);assert(amplitude(pcm,1000)>0.77);
        auto weak=signal(rate,0.3,1000,deviation,0,1);
        demod.process(weak.data(),int(weak.size()),pcm);
        assert(!demod.squelchOpen());raw=pcm;demod.applyPlaybackSquelch(pcm);
        assert(amplitude(raw,1000)>0.1); // raw fixed-rate PCM remains usable when playback is gated
        for(size_t i=640;i<pcm.size();++i) assert(pcm[i]==0);
        demod.setSquelch(-120);assert(demod.squelchOpen());
        demod.applyPlaybackSquelch(raw);assert(amplitude(raw,1000)>0.1);
        demod.discontinuity();assert(demod.tune(-200000));
        std::cout<<"NFM "<<rate<<" width="<<width<<" 1kHz amplitude="<<gain<<"; fragmentation, offsets, audio LPF and playback-only squelch PASS\n";
    }
    // Changing mode/filter is a discontinuity; SQL-only changes preserve filters.
    for(int rate:{1024000,2048000}) {
        sdr::FmReceiver engine(rate);sdr::WfmDemodulator original(rate);
        auto iq=signal(rate,0.2,1000,50000);std::vector<float> a,b;
        engine.process(iq.data(),int(iq.size()),a);engine.applyPlaybackSquelch(a);original.process(iq.data(),int(iq.size()),b);assert(a==b);
        assert(engine.configure(1,12500,-120));assert(!engine.configure(1,12500,-40));
        assert(engine.configure(1,25000,-120));assert(engine.configure(0,12500,-120));
        sdr::WfmDemodulator fresh(rate);engine.process(iq.data(),int(iq.size()),a);fresh.process(iq.data(),int(iq.size()),b);assert(a==b);
        std::cout<<"mode switch "<<rate<<": original WFM bit-identical and reset/reconfigure PASS\n";
    }
    // Strong distant interferer must not create a false open after the narrow channel filter.
    sdr::NfmDemodulator filter(1024000,12500);filter.setSquelch(-30);std::vector<float> out;
    auto adjacent=signal(1024000,0.25,1000,2000,25000);
    filter.process(adjacent.data(),int(adjacent.size()),out);assert(!filter.squelchOpen());assert(filter.levelDbfs()< -60);
    auto seconds=std::chrono::duration<double>(std::chrono::steady_clock::now()-start).count();
    std::cout<<"PASS: out-of-channel squelch rejection; all checks in "<<seconds<<" s\n";
}
