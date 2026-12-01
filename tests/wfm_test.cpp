#include "../app/src/main/cpp/wfm.h"
#include "../app/src/main/cpp/audio_buffer.h"
#include <cassert>
#include <iostream>
#include <chrono>
#include <random>

std::vector<uint8_t> modulate(int rate,double seconds,double audioHz,double deviation,double offset=0,double dc=0) {
    std::vector<uint8_t> iq(size_t(rate*seconds)*2);double phase=0;
    for(size_t i=0;i<iq.size()/2;++i) {
        phase+=2*sdr::PI*(offset+deviation*std::sin(2*sdr::PI*audioHz*i/rate))/rate;
        phase=std::remainder(phase,2*sdr::PI);
        iq[i*2]=uint8_t(std::clamp(std::round(127.5+dc+80*std::cos(phase)),0.,255.));
        iq[i*2+1]=uint8_t(std::clamp(std::round(127.5+dc+80*std::sin(phase)),0.,255.));
    }return iq;
}
std::vector<float> decode(const std::vector<uint8_t>& iq,int rate,int block) {
    sdr::WfmDemodulator demod(rate);std::vector<float> all,part;
    for(size_t i=0;i<iq.size();i+=block) {
        demod.process(iq.data()+i,int(std::min<size_t>(block,iq.size()-i)),part);
        all.insert(all.end(),part.begin(),part.end());
    }return all;
}
double amplitude(const std::vector<float>& pcm,double hz) {
    double re=0,im=0;size_t start=pcm.size()/4;
    for(size_t i=start;i<pcm.size();++i) {assert(std::isfinite(pcm[i]));re+=pcm[i]*std::cos(2*sdr::PI*hz*i/64000);im+=pcm[i]*std::sin(2*sdr::PI*hz*i/64000);}
    return 2*std::hypot(re,im)/(pcm.size()-start);
}
void clockTest(double ppm,int outputRate) {
    sdr::AudioBuffer buffer;std::vector<float> producer(1024,0.2f),output(outputRate/100);
    double deadline=0;const double interval=1024/(64000*(1+ppm*1e-6));
    for(int block=0;block<180000;++block) { // 30 minutes, no wall-clock waiting
        const double time=block*0.01;
        while(deadline<=time) {buffer.push(producer.data(),producer.size());deadline+=interval;}
        buffer.render(output.data(),int(output.size()),outputRate);
        for(auto v:output)assert(std::isfinite(v) && std::abs(v)<=0.95f);
    }
    assert(buffer.underflowEvents()==0);assert(buffer.overflowFrames()==0);
    assert(buffer.queued()>2000 && buffer.queued()<6500);
    std::cout<<"clock "<<ppm<<" ppm @ "<<outputRate<<" Hz: queue="<<buffer.queued()<<" correction="<<buffer.ppm()<<" ppm\n";
}
double maxStep(const std::vector<float>& v,size_t from=1) {
    double m=0;for(size_t i=std::max<size_t>(from,1);i<v.size();++i)m=std::max(m,double(std::abs(v[i]-v[i-1])));return m;
}
void tuningTests() {
    for(int rate:{1024000,2048000}) {
        // Unmodulated carrier at +200 kHz. A 20 kHz drag step must slew (no
        // discontinuity) and the mistuning DC must ramp, not step.
        const auto carrier=modulate(rate,0.3,1000,0,200000);
        sdr::WfmDemodulator demod(rate);
        assert(demod.tune(200000));                 // first large move snaps
        std::vector<float> all,part;const int block=8192;
        size_t changeAt=0;
        for(size_t i=0;i<carrier.size();i+=block) {
            if(i==carrier.size()/2/block*block) { assert(!demod.tune(220000));changeAt=all.size(); }
            demod.process(carrier.data()+i,int(std::min<size_t>(block,carrier.size()-i)),part);
            all.insert(all.end(),part.begin(),part.end());
        }
        assert(demod.currentOffset()==220000);
        const std::vector<float> after(all.begin()+changeAt-64,all.end());
        const double step=maxStep(after);
        assert(step<0.01);
        // Large jump snaps and reports a discontinuity; retune marker forces a snap.
        assert(demod.tune(-150000));
        assert(!demod.tune(-150000));
        demod.discontinuity();
        assert(demod.tune(-150000));
        std::cout<<"tuning "<<rate<<": 20 kHz slew max sample step="<<step<<", snap/discontinuity ok\n";
    }
    {   // Dip: audio continues after the mark; fade out/in, no starvation.
        sdr::AudioBuffer buffer;buffer.gain.store(1);
        std::vector<float> tone(8000,0.5f),out(480),all;
        buffer.push(tone.data(),tone.size());buffer.markDiscontinuity();buffer.push(tone.data(),tone.size());
        for(int k=0;k<20;++k) {buffer.render(out.data(),480,48000);all.insert(all.end(),out.begin(),out.end());}
        assert(buffer.underflowEvents()==0 && buffer.silentGapEvents()==0 && buffer.discontinuityEvents()==1);
        const double dip=*std::min_element(all.begin()+1000,all.end());
        assert(dip<0.05);                         // audio actually dipped at the mark
        assert(maxStep(all)<0.01);                // no click: max 1/240 per frame
        assert(all.back()>0.49f);
        std::cout<<"dip: min="<<dip<<" max step="<<maxStep(all)<<"\n";
    }
    {   // Retune gap: nothing follows the mark. Fade to silence, no starvation count,
        // then re-prime with a ramp when new audio arrives.
        sdr::AudioBuffer buffer;buffer.gain.store(1);
        std::vector<float> tone(8000,0.5f),out(480),all;
        buffer.push(tone.data(),tone.size());buffer.markDiscontinuity();
        for(int k=0;k<40;++k) {buffer.render(out.data(),480,48000);all.insert(all.end(),out.begin(),out.end());}
        assert(buffer.underflowEvents()==0 && buffer.silentGapEvents()==1);
        assert(all.back()==0 && maxStep(all)<0.01);
        buffer.push(tone.data(),tone.size());
        for(int k=0;k<10;++k) {buffer.render(out.data(),480,48000);all.insert(all.end(),out.begin(),out.end());}
        assert(buffer.underflowEvents()==0 && all.back()>0.49f && maxStep(all)<0.01);
        std::cout<<"retune gap: silent, not counted as starvation, smooth re-entry\n";
    }
}
void queuedBoundaryTests() {
    { // Regression: a second marker must not overwrite the first queued fade.
        sdr::AudioBuffer b;b.gain.store(1.f);
        std::vector<float> old(4096,.5f),mid(1024,-.5f),last(4096,.5f),warm(2048),out(6000);
        b.push(old.data(),old.size());b.render(warm.data(),warm.size(),64000);
        b.markDiscontinuity();b.push(mid.data(),mid.size());
        b.markDiscontinuity();b.push(last.data(),last.size());
        b.render(out.data(),out.size(),64000);
        const auto jump=maxStep(out);
        assert(jump<0.01);assert(b.handledDiscontinuities()==2);
        assert(b.discontinuityEvents()==2);assert(b.underflowEvents()==0);
        std::cout<<"two queued markers: max PCM step="<<jump<<", both handled\n";
    }
    { // Exercise marker-ring wrap and repeated duplicate tail notifications.
        sdr::AudioBuffer b;b.gain.store(1.f);
        std::vector<float> first(4096,.2f),block(512,.2f),out(512);
        b.push(first.data(),first.size());
        for(int i=0;i<17000;i++) {
            b.markDiscontinuity();b.markDiscontinuity();
            b.push(block.data(),block.size());b.render(out.data(),out.size(),64000);
            assert(maxStep(out)<0.01);
        }
        std::vector<float> tail(5000,.2f),drain(8192);
        b.push(tail.data(),tail.size());b.render(drain.data(),drain.size(),64000);
        assert(b.discontinuityEvents()==17000);assert(b.handledDiscontinuities()==17000);
        assert(b.overflowFrames()==0);assert(b.underflowEvents()==0);
        std::cout<<"marker wrap: 17000 ordered boundaries, duplicate tails coalesced\n";
    }
}
int main() {
    queuedBoundaryTests();
    tuningTests();
    const auto started=std::chrono::steady_clock::now();
    for(int rate:{1024000,2048000}) {
        for(double offset:{-200000.,200000.}) {
            auto shifted=modulate(rate,0.2,1000,50000,offset);
            sdr::WfmDemodulator tuned(rate);tuned.tune(offset);
            std::vector<float> all,part;
            for(size_t i=0;i<shifted.size();i+=32768) {
                tuned.process(shifted.data()+i,int(std::min<size_t>(32768,shifted.size()-i)),part);
                all.insert(all.end(),part.begin(),part.end());
            }
            assert(std::abs(amplitude(all,1000)-0.636)<0.03);
        }
        const auto iq=modulate(rate,0.4,1000,50000);
        const auto pcm=decode(iq,rate,32768);
        const auto fragmented=decode(iq,rate,137*2);
        assert(pcm.size()==25600);assert(pcm==fragmented);
        const auto a=amplitude(pcm,1000);
        const double expected=(50000./75000)/std::sqrt(1+std::pow(2*sdr::PI*1000*50e-6,2));
        assert(std::abs(a-expected)<0.025);
        assert(amplitude(pcm,2000)<0.005);
        auto pilot=decode(modulate(rate,0.4,19000,10000),rate,32768);
        assert(amplitude(pilot,19000)<0.003);
        auto carrier=decode(modulate(rate,0.4,1000,0,5000),rate,32768);
        assert(amplitude(carrier,1000)<0.002);
        auto dcOffset=decode(modulate(rate,0.4,1000,50000,0,3),rate,32768);
        assert(std::abs(amplitude(dcOffset,1000)-expected)<0.035);
        std::cout<<"WFM "<<rate<<": 1 kHz amplitude="<<a<<", fragmentation exact, pilot rejected, carrier/DC checks passed\n";
    }
    for(double drift:{-200.,0.,200.})clockTest(drift,48000);
    clockTest(200.,44100);
    sdr::AudioBuffer buffer;std::vector<float> data(20000,0.1f),out(480);
    buffer.push(data.data(),data.size());assert(buffer.overflowFrames()==3616);
    for(int i=0;i<100;++i)buffer.render(out.data(),480,48000);
    assert(buffer.underflowEvents()==1);
    buffer.push(data.data(),5000);buffer.render(out.data(),480,48000);assert(out.back()>0);
    buffer.gain.store(0);buffer.render(out.data(),480,48000);for(float v:out)assert(v==0);
    std::cout<<"PASS: bounded overflow, starvation/re-prime, mute, 30-minute clock drift simulation; seconds="<<std::chrono::duration<double>(std::chrono::steady_clock::now()-started).count()<<"\n";
}
