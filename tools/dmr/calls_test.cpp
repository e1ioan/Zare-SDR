// SPDX-License-Identifier: GPL-3.0-or-later
#include "dmr_engine.h"
#include <cassert>
#include <fstream>
#include <iostream>
using namespace zare;
int keyAlgorithm=0x25;
std::vector<DmrCallEvent> run(const char* path,size_t chunk,bool key,int expectedPrivacy=1,int term=0) {
    std::ifstream in(path,std::ios::binary);std::vector<int16_t> pcm;
    int16_t v;while(in.read((char*)&v,2))pcm.push_back(v);
    assert(!pcm.empty());DmrEngine d;d.enableCallEvents();uint8_t k[32];for(int i=0;i<32;++i)k[i]=i;
    if(key)d.setKey(k,dmrKeyBytes(keyAlgorithm),keyAlgorithm,7);
    std::vector<DmrCallEvent> events;
    for(size_t n=0;n<pcm.size();n+=chunk){d.push(pcm.data()+n,std::min(chunk,pcm.size()-n),n);d.drain();auto e=d.drainEvents();events.insert(events.end(),e.begin(),e.end());}
    d.finish();auto e=d.drainEvents();events.insert(events.end(),e.begin(),e.end());assert(d.drainEvents().empty());d.finish();assert(d.drainEvents().empty());
    bool active[2]={};uint64_t last[2]={};int starts=0,ends=0,terminators=0;
    for(const auto& e:events){int s=e.slot-1;assert(s>=0&&s<2);assert(e.sample<pcm.size());assert(e.sample>=last[s]);last[s]=e.sample;
        if(e.kind==DmrCallKind::Start){assert(!active[s]);active[s]=true;++starts;}
        else {assert(active[s]);if(e.kind==DmrCallKind::End){active[s]=false;++ends;}}
        if(e.reason==DmrCallReason::Terminator)++terminators;
        assert(e.privacy==expectedPrivacy);if(!key)assert(!e.decrypted);if(e.decrypted)assert(e.algorithm==keyAlgorithm);
    }
    assert(terminators==term);
    assert(starts==2 && ends==2 && !active[0]&&!active[1]);return events;
}
int main(int argc,char** argv){
    if(argc==4 && std::string(argv[1])=="--algorithm") {
        keyAlgorithm=std::stoi(argv[2],nullptr,0);assert(dmrKeyBytes(keyAlgorithm));argv+=2;argc-=2;
    }
    if(argc==5 && std::string(argv[1])=="--status") {
        std::ifstream input(argv[2],std::ios::binary);assert(input);DmrEngine d;
        int id=std::stoi(argv[3]),expected=std::stoi(argv[4]);uint8_t key[32];for(int n=0;n<32;++n)key[n]=n;
        if(id>=0)d.setAesKey(key,id);
        int16_t pcm[4096];uint64_t first=0;bool found=false;
        while(input.read((char*)pcm,sizeof(pcm)) || input.gcount()) {
            auto n=input.gcount()/2;d.push(pcm,n,first);first+=n;d.drain();
            auto status=d.keyStatus(1);found|=status[3]==expected;
        }
        assert(found);std::cout<<"PI/key status "<<expected<<": PASS\n";return 0;
    }
    DmrCalls c;c.enabled=true;DSDcc::DSDDMR::SlotInfo i{};i.valid=true;i.source=123;i.target=91;i.colorCode=4;i.privacy=1;i.group=true;i.slotKnown=true;
    c.observe(0,100,i,false,-1);c.observe(0,1000,i,false,-1);assert(c.drain().size()==1);
    c.tick(48999);assert(c.drain().empty());c.tick(49000);auto end=c.drain();assert(end.size()==1&&end[0].reason==DmrCallReason::Timeout);
    c.observe(0,50000,i,false,-1);i.source=124;c.observe(0,50001,i,false,-1);auto replaced=c.drain();assert(replaced.size()==3&&replaced[1].kind==DmrCallKind::End&&replaced[1].reason==DmrCallReason::Replaced);
    i.inputKind=1;i.slotKnown=false;c.observe(1,50002,i,false,-1);assert(!c.drain()[0].slotKnown);
    c.observe(0,50003,i,true,7);c.drain();c.endAll(51000,DmrCallReason::InputChanged);assert(c.drain().size()==2);c.endAll(51001,DmrCallReason::Reset);assert(c.drain().empty());
    DmrCalls bounded;bounded.enabled=true;bool failed=false;
    try{for(int n=0;n<66;++n){bounded.observe(0,n,i,false,-1);bounded.end(0,n,DmrCallReason::Reset);}}catch(const std::runtime_error&){failed=true;}
    assert(failed&&bounded.drain().size()==64);
    if(argc>2){run(argv[1],16384,false,std::stoi(argv[2]),std::stoi(argv[3]));std::cout<<"on-air terminator fixture: PASS\n";return 0;}
    if(argc>1){auto a=run(argv[1],16384,false),b=run(argv[1],73,false),k=run(argv[1],16384,true);assert(a.size()==b.size());
        for(size_t n=0;n<a.size();++n)assert(a[n].kind==b[n].kind&&a[n].sample==b[n].sample&&a[n].id==b[n].id);
        bool decrypted=false;for(const auto& e:k)decrypted|=e.decrypted;assert(decrypted);
        std::cout<<"protected fixture events without key="<<a.size()<<" keyed="<<k.size()<<"; chunk invariant\n";
    }
    std::cout<<"call lifecycle, unknown mobile slot, duplicate suppression, timeout, replacement, bounded overflow: PASS\n";
}
