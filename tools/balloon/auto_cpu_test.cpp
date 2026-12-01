// SPDX-License-Identifier: GPL-3.0-or-later
#include "../../app/src/main/cpp/consumers/wenet_pool_consumer.h"
#include <fstream>
#include <iostream>
#include <cassert>
#include <ctime>
#include <sched.h>
using namespace sdr;
uint64_t cpu(){timespec t{};assert(clock_gettime(CLOCK_THREAD_CPUTIME_ID,&t)==0);return uint64_t(t.tv_sec)*1000000000+t.tv_nsec;}
int main(int argc,char**argv){
    cpu_set_t available,one;CPU_ZERO(&available);assert(sched_getaffinity(0,sizeof(available),&available)==0);
    int core=0;while(core<CPU_SETSIZE && !CPU_ISSET(core,&available))++core;assert(core<CPU_SETSIZE);
    CPU_ZERO(&one);CPU_SET(core,&one);assert(sched_setaffinity(0,sizeof(one),&one)==0);
    assert(argc==4);const uint32_t rate=std::stoul(argv[1]);const int expected=std::stoi(argv[2]);
    WenetPoolConsumer c({balloon::WenetProfile::Auto,rate,0,double(rate)},434000000,2);
    BlockMeta m;m.sampleRate=rate;m.centerHz=434000000;m.generation=1;m.first=0;
    c.reconfigure(m);
    std::ifstream in(argv[3],std::ios::binary);std::array<cf32,4096> iq;WenetPoolBatch b;
    uint64_t ns[2]{},samples[2]{},packets=0,transitions=0;int previous=-1;
    while(in.read(reinterpret_cast<char*>(iq.data()),sizeof(iq)) || in.gcount()) {
        m.count=in.gcount()/sizeof(cf32);const auto start=cpu();c.process(iq.data(),m);const auto elapsed=cpu()-start;
        assert(c.read(b));assert(b.eligibleMask==7);
        if(b.selected==previous){int phase=previous<0?0:1;ns[phase]+=elapsed;samples[phase]+=m.count;}else ++transitions;
        for(uint32_t i=0;i<b.count;++i){assert(b.profiles[i]==expected);++packets;}
        previous=b.selected;m.first+=m.count;
    }
    assert(packets && previous==expected && samples[0] && samples[1] && transitions==1);
    // No DSP output is synthesized at EOF; every copied packet is consumed once.
    assert(!c.read(b));auto epoch=c.epoch();c.retire();assert(!c.current(epoch));assert(!c.read(b));
    std::cout<<"{\"cpuCore\":"<<core<<",\"rate\":"<<rate<<",\"profile\":"<<expected<<",\"packets\":"<<packets<<",\"searchCpuNs\":"<<ns[0]<<",\"searchSamples\":"<<samples[0]<<",\"searchRTF\":"<<double(ns[0])*rate/(1e9*samples[0])<<",\"lockedCpuNs\":"<<ns[1]<<",\"lockedSamples\":"<<samples[1]<<",\"lockedRTF\":"<<double(ns[1])*rate/(1e9*samples[1])<<",\"transitionBlocksExcluded\":"<<transitions<<"}\n";
}
