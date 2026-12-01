// SPDX-License-Identifier: GPL-3.0-or-later
#include "dmr_iq.h"
#include <algorithm>
#include <cassert>
#include <fstream>
#include <iostream>
#include <map>
#include <string>

using namespace zare;
using speech::EventKind;
namespace {
constexpr uint64_t origin=(1ULL<<32)+17;
constexpr int rate=1024000;
std::vector<uint8_t> load(const char* path) {
    std::ifstream f(path,std::ios::binary);assert(f);
    std::vector<uint8_t> out(std::istreambuf_iterator<char>(f),{});
    assert(out.size()>0 && !(out.size()%2));
    return out;
}
void key(DmrIqEngine& e) {
    std::array<uint8_t,32> bytes{};
    for(unsigned n=0;n<bytes.size();++n)bytes[n]=n;
    e.setKey(bytes.data(),bytes.size(),0x25,7);
}
struct Monitor {
    std::map<uint64_t,uint64_t> active;
    std::vector<uint64_t> started;
    unsigned count=0,resets=0,messages=0,positions=0;
    DmrIqSpeechEvent last{};
    void speech(DmrIqEngine& e,uint64_t ticket) {
        for(auto& a:e.drainSpeech(ticket)) {
            assert(e.current(a));
            auto& u=a.event.unit;
            if(a.event.kind==EventKind::ResetAll) {active.clear();++resets;continue;}
            if(a.event.kind==EventKind::Start) {
                assert(u.token && !active.count(u.token));
                assert(std::find(started.begin(),started.end(),u.token)==started.end());
                active[u.token]=0;started.push_back(u.token);continue;
            }
            assert(active.at(u.token)==u.ordinal);
            if(a.event.kind==EventKind::End) {active.erase(u.token);continue;}
            assert(a.position.sample>=origin && a.position.third<3);
            assert(!a.event.protectedVoice || a.event.keyApplied);
            ++active[u.token];++count;
            last=a;
        }
    }
    void other(DmrIqEngine& e,uint64_t ticket) {
        e.drain(ticket);e.drainEvents(ticket);
        for(auto& a:e.drainData(ticket)) {
            assert(e.current(a));
            if(a.event.kind==DmrDataKind::Message){assert(a.event.text=="DATA TEST 001");++messages;}
            if(a.event.kind==DmrDataKind::LocationReport){assert(a.event.text.find("4100.000,N,00800.000,W")!=std::string::npos);++positions;}
        }
    }
};
void push(DmrIqEngine& e,const std::vector<uint8_t>& iq,size_t& pos,uint64_t& clock,
          uint64_t ticket,Monitor& monitor,bool drain=true) {
    size_t count=std::min(size_t(8190+(pos%2)),iq.size()-pos);
    assert(count && !(count%2));
    assert(e.push(iq.data()+pos,count,clock,ticket));
    pos+=count;clock+=count/2;
    monitor.other(e,ticket);
    if(drain)monitor.speech(e,ticket);
}
}

int main(int argc,char** argv) {
    assert(argc==4);
    auto encrypted=load(argv[1]),sms=load(argv[2]),gnss=load(argv[3]);
    DmrIqSource src{"split","one",rate,433000000,433100000,{}};
    uint64_t ticket=0;
    DmrIqEngine e;
    for(int action=0;action<4;++action) {
        Monitor m;
        e.start(src,origin,++ticket);e.enableCallEvents();key(e);e.enableSpeechUnits(true);
        size_t pos=0;uint64_t clock=origin;
        while(m.count<48 && pos<encrypted.size())push(e,encrypted,pos,clock,ticket,m);
        assert(m.count>=48 && m.last.event.keyApplied);
        auto old=m.last;
        const auto n=m.count;
        if(action==0)e.setKey(nullptr,0,-1,-1); // key removal
        if(action==1)key(e); // same selected key, new context has no PI
        if(action==2)clock+=rate; // a gap loses the original cipher phase
        if(action==3)e.enableSpeechUnits(false);
        if(action!=2)assert(!e.current(old));
        while(pos<encrypted.size())push(e,encrypted,pos,clock,ticket,m);
        assert(!e.current(old) && m.count==n);
        assert(m.resets>=2);
        e.finish(ticket);m.speech(e,ticket);e.finish(ticket);
        assert(e.drainSpeech(ticket).empty() && m.active.empty());
        assert(e.drainSpeech(ticket-1).empty());
        if(action==3)assert(e.voiceStats().admitted>m.count); // no provider, admission continues
        e.cancel();assert(!e.current(old) && e.drainSpeech(ticket).empty());
    }
    // Retune/new engine cannot reuse the old call token. Natural EOF drains
    // the last accepted units/start/end once; overflow retires all old tokens.
    Monitor m;
    e.start(src,origin,++ticket);e.enableCallEvents();key(e);e.enableSpeechUnits(true);
    size_t pos=0;uint64_t clock=origin;
    while(m.count<48)push(e,encrypted,pos,clock,ticket,m);
    auto before=m.last;
    src.segmentId="two";
    e.start(src,origin,++ticket);e.enableCallEvents();key(e);e.enableSpeechUnits(true);
    pos=0;clock=origin;
    assert(!e.current(before) && e.drainSpeech(ticket-1).empty());
    while(m.count<96)push(e,encrypted,pos,clock,ticket,m);
    assert(m.last.event.unit.token!=before.event.unit.token);
    auto stale=m.last;
    // A disconnected/slow provider leaves the bounded queue unread. Data
    // and existing call events must continue to drain on their own paths.
    while(pos<encrypted.size())push(e,encrypted,pos,clock,ticket,m,false);
    assert(e.speechDrops()>0 && !e.current(stale));
    // Separate the independently generated RF recordings with two seconds
    // of idle input so they do not splice an active burst into a packet.
    const std::vector<uint8_t> idle(rate*4,128);
    pos=0;
    while(pos<idle.size())push(e,idle,pos,clock,ticket,m,false);
    for(const auto* data:{&sms,&gnss}) {
        pos=0;
        while(pos<data->size())push(e,*data,pos,clock,ticket,m,false);
    }
    e.finish(ticket);m.speech(e,ticket);m.other(e,ticket);
    std::cerr<<"After unread provider: sessions="<<m.active.size()<<" SMS="<<m.messages<<" positions="<<m.positions<<"\n";
    assert(m.active.empty() && m.messages==3 && m.positions==3);
    assert(e.drainSpeech(ticket).empty());
    e.finish(ticket);assert(e.drainSpeech(ticket).empty());
    if(!ZARE_DMR_BUILTIN_CODEC)assert(!e.voiceStats().emitted);
    std::cout<<"Speech lifecycle: key clear/reload, gap, disable, retune/cancel, unique tokens, bounded overflow, EOF, >32-bit IQ clocks; 3 SMS + 3 GNSS while provider unread\n";

    // Compare the compatibility IQ entry with the production normalized
    // discriminator/pool boundary at the original complex-sample clock.
    DmrIqEngine direct, pooled;
    DmrIqFrontend frontend(src);
    frontend.reset(origin);
    direct.start(src,origin,1);pooled.startPcm(src,origin,1);
    for(auto* engine:{&direct,&pooled}) {key(*engine);engine->enableSpeechUnits(true);}
    unsigned equivalent=0;
    auto compare=[&] {
        auto a=direct.drainSpeech(1),b=pooled.drainSpeech(1);
        assert(a.size()==b.size());
        for(size_t i=0;i<a.size();++i) {
            const auto& x=a[i].event;const auto& y=b[i].event;
            assert(x.kind==y.kind && x.slot==y.slot && x.unit.ordinal==y.unit.ordinal);
            assert(x.unit.bits==y.unit.bits && x.unit.quality.first==y.unit.quality.first &&
                   x.unit.quality.total==y.unit.quality.total && x.unit.quality.erasure==y.unit.quality.erasure);
            assert(a[i].position==b[i].position && x.pcmIndex==y.pcmIndex &&
                   x.protectedVoice==y.protectedVoice && x.keyApplied==y.keyApplied);
            if(x.kind==EventKind::Unit)++equivalent;
        }
        direct.drain(1);pooled.drain(1);
    };
    for(size_t offset=0;offset<encrypted.size();) {
        const auto bytes=std::min(size_t(8190),encrypted.size()-offset);
        const uint64_t first=origin+offset/2;
        assert(direct.push(encrypted.data()+offset,bytes,first,1));
        auto block=frontend.process(encrypted.data()+offset,bytes,first);
        assert(pooled.pushPcm(block,first,first+bytes/2,1));
        offset+=bytes;compare();
    }
    direct.finish(1);pooled.finish(1);compare();
    assert(equivalent>400);
    std::cout<<"Pool discriminator and IQ compatibility entry: "<<equivalent<<" identical units, quality and source positions\n";
}
