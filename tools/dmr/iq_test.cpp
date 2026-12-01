// SPDX-License-Identifier: GPL-3.0-or-later
#include "dmr_iq.h"
#include <cassert>
#include <cmath>
#include <cstdio>
#include <limits>
#include <stdexcept>
#ifdef NDEBUG
#error "DMR IQ regression assertions must remain enabled"
#endif
namespace {
constexpr double pi=3.14159265358979323846;
std::vector<uint8_t> tone(int rate,int offset,int size) {
    std::vector<uint8_t> iq(size*2);
    for(int n=0;n<size;++n) {
        double angle=2*pi*(offset+1000.0)*n/rate;
        iq[n*2]=(uint8_t)std::lround(127.5+90*std::cos(angle));
        iq[n*2+1]=(uint8_t)std::lround(127.5+90*std::sin(angle));
    }
    return iq;
}
std::vector<int16_t> process(const zare::DmrIqSource& source,const std::vector<uint8_t>& iq,size_t chunk,uint64_t origin) {
    zare::DmrIqFrontend frontend(source);frontend.reset(origin);
    std::vector<int16_t> pcm;uint64_t previousOrdinal=0;bool first=true;
    for(size_t pos=0;pos<iq.size()/2;pos+=chunk) {
        auto n=std::min(chunk,iq.size()/2-pos);
        auto block=frontend.process(iq.data()+pos*2,n*2,origin+pos);
        if(block.count) {
            if(!first)assert(block.first==previousOrdinal+1);
            for(size_t k=0;k<block.count;++k) {
                auto ordinal=block.first+k;
                auto position=frontend.position(ordinal);
                // Independently fixed design delays for the two supported rates.
                uint64_t factor=source.sampleRate/64000, delay=source.sampleRate==1024000?1896:3792;
                uint64_t thirds=ordinal*4*factor+3*(factor-1)-3*delay;
                assert(position.sample==origin+thirds/3 && position.third==thirds%3);
                assert(position.sample>=origin && position.sample<origin+pos+n);
                previousOrdinal=ordinal;first=false;
                pcm.push_back(block.pcm[k]);
            }
        }
    }
    assert(pcm.size()>1000);
    double sum=0;for(size_t n=500;n<pcm.size();++n)sum+=pcm[n];
    double mean=sum/(pcm.size()-500);
    assert(std::abs(mean-8192)<20); // 1kHz residual -> 8192 discriminator units
    return pcm;
}
}
void timingTest(int rate) {
    const int offset=100000;
    zare::DmrIqFrontend frontend({"phase","known",rate,433000000,433000000+offset,{}});
    std::array<uint8_t,32768> iq;uint64_t first=0;double square=0;size_t measured=0;
    for(int block=0;block<8;++block) {
        for(size_t n=0;n<16384;++n) {
            double t=double(first+n)/rate;
            double angle=2*pi*offset*t+5*std::sin(2*pi*300*t);
            iq[n*2]=(uint8_t)std::lround(127.5+100*std::cos(angle));
            iq[n*2+1]=(uint8_t)std::lround(127.5+100*std::sin(angle));
        }
        auto output=frontend.process(iq.data(),iq.size(),first);first+=16384;
        for(size_t n=0;n<output.count;++n) {
            auto ordinal=output.first+n;
            if(ordinal<400)continue;
            auto pos=frontend.position(ordinal);
            double t=(pos.sample+pos.third/3.0)/rate;
            double expected=1500*32768.0/4000*std::cos(2*pi*300*t);
            double error=output.pcm[n]-expected;square+=error*error;++measured;
        }
    }
    assert(measured>1000);
    double rms=std::sqrt(square/measured);
    printf("%d sample-clock FM waveform RMS error %.3f units\n",rate,rms);
    assert(rms<30); // verifies actual filter/derivative timing, not just clock arithmetic
}
int main(int argc,char**argv) {
    timingTest(1024000);timingTest(2048000);
    for(int rate:{1024000,2048000})for(int offset:{0,100000,-100000}) {
        zare::DmrIqSource source{"test","segment",rate,433000000,433000000+offset,123456789};
        auto iq=tone(rate,offset,rate/20);
        auto a=process(source,iq,16384,123456789012345ULL);
        auto b=process(source,iq,1,123456789012345ULL);
        assert(a==b);
    }
    zare::DmrIqSource source{"test","one",1024000,433000000,433000000,{}};
    auto iq=tone(1024000,0,16384);
    zare::DmrIqEngine engine;
    engine.start(source,0,11);auto old=engine.generation();
    assert(!engine.push(iq.data(),iq.size(),0,10)); // stale producer
    assert(!engine.push(iq.data(),3,0,11));        // malformed CU8
    assert(engine.stats().complexSamples==0);
    assert(engine.push(iq.data(),iq.size(),0,11));
    assert(engine.push(iq.data(),iq.size(),99999,11));
    assert(engine.generation()>old && engine.stats().gaps==1);
    engine.finish(10);assert(engine.push(iq.data(),iq.size(),99999+16384,11));
    engine.finish(11);auto input=engine.stats().complexSamples;engine.finish(11);
    assert(!engine.push(iq.data(),iq.size(),99999+32768,11));
    assert(engine.stats().complexSamples==input);
    source.segmentId="two";engine.start(source,0,12);old=engine.generation();
    try {auto bad=source;bad.sampleRate=48000;engine.start(bad,0,13);assert(false);}catch(const std::invalid_argument&){}
    for(auto retired:{uint64_t(11),uint64_t(12)}) {
        try {engine.start(source,0,retired);assert(false);}catch(const std::invalid_argument&){}
    }
    assert(engine.generation()==old && engine.push(iq.data(),iq.size(),0,12));
    zare::DmrIqAudio saved; saved.generation=engine.generation();saved.ticket=12;
    assert(engine.current(saved));engine.cancel();assert(!engine.current(saved));
    try {engine.start(source,0,12);assert(false);}catch(const std::invalid_argument&){}
    assert(engine.drain(12).empty() && !engine.push(iq.data(),iq.size(),16384,12));
    try {auto bad=source;bad.channelHz+=600000;zare::DmrIqFrontend f(bad);assert(false);}catch(const std::invalid_argument&){}
    engine.start(source,INT64_MAX-16384,14);
    assert(engine.push(iq.data(),iq.size(),INT64_MAX-16384,14));
    assert(!engine.push(iq.data(),2,INT64_MAX,14)); // no signed clock overflow
    if(argc==4) {
        int rate=std::stoi(argv[2]);int64_t offset=std::stoll(argv[3]);
        FILE* file=fopen(argv[1],"rb");assert(file);
        engine.start({"busy","hold",rate,433000000,433000000+offset,{}},0,20);
        std::vector<uint8_t> buffer(32768);uint64_t first=0;size_t n;
        while((n=fread(buffer.data(),1,buffer.size(),file))) {
            assert(engine.push(buffer.data(),n,first,20));first+=n/2;
        }
        fclose(file);engine.finish(20);
        assert(engine.stats().outputDrops>0 && engine.stats().outputHighWater==48);
        assert(engine.drain(19).empty()); // stale drain must not consume current output
        auto frames=engine.drain(20);assert(frames.size()==48);
        for(const auto& f:frames)assert(engine.current(f) && f.observedPosition.sample<first);
        engine.start({"busy","new",rate,433000000,433000000+offset,{}},0,21);
        assert(!engine.current(frames.back()) && engine.drain(21).empty());
    }
    puts("IQ tests passed: both rates, +/-100kHz tuning, exact block invariance, rational clocks, bounds, gaps, stale tickets, EOF, restart and cancellation");
}
