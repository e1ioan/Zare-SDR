// SPDX-License-Identifier: GPL-3.0-or-later
#include "dmr_iq.h"
#include <cassert>
#include <fstream>
#include <iostream>
#include <vector>
int main(int argc,char**argv) {
    assert(argc==2);std::ifstream f(argv[1],std::ios::binary);assert(f);
    std::vector<uint8_t> iq(std::istreambuf_iterator<char>(f),{});assert(!iq.empty() && iq.size()%2==0);
    const uint64_t origin=(1ULL<<32)+17;
    zare::DmrIqSource source{"fixture","segment-1",1024000,433000000,433100000,{}};
    zare::DmrIqEngine e;
    auto push=[&](size_t begin,size_t end,uint64_t base,uint64_t ticket) {
        for(size_t at=begin;at<end;) {
            size_t n=std::min(size_t(32768),end-at);assert(e.push(iq.data()+at,n,base+at/2,ticket));e.drain(ticket);at+=n;
        }
    };
    e.start(source,origin,1);push(0,iq.size(),origin,1);
    assert(e.drainData(2).empty());auto events=e.drainData(1);assert(events.size()==3);
    for(const auto& a:events){assert(e.current(a));assert(a.source.sourceId=="fixture" && a.source.segmentId=="segment-1");}
    e.finish(1);e.finish(1);assert(e.drainData(1).empty());assert(e.current(events[0]));
    e.setKey(nullptr,0,-1,-1);assert(!e.current(events[0]));assert(e.drainData(1).empty());
    e.start(source,origin,2);push(0,iq.size(),origin,2);e.setKey(nullptr,0,-1,-1);assert(e.drainData(2).empty());
    e.start(source,origin,3);push(0,iq.size(),origin,3);source.segmentId="segment-2";e.start(source,origin,4);assert(e.drainData(3).empty() && e.drainData(4).empty());
    // Gap after a validated header: lose only that incomplete packet, recover
    // on later independently validated headers; never join across source gap.
    const size_t cut=(events[0].firstPosition.sample-origin+64)*2;
    assert(cut+32768<iq.size());push(0,cut,origin,4);push(cut+32768,iq.size(),origin,4);
    auto after=e.drainData(4);assert(after.size()==2 && e.stats().gaps==1);
    for(const auto& a:after)assert(a.firstPosition.sample>origin+cut/2);
    e.cancel();assert(e.drainData(4).empty() && !e.current(after[0]));
    e.start(source,origin,5);
    for(int repeat=0;repeat<12;++repeat)push(0,iq.size(),origin+uint64_t(repeat)*iq.size()/2,5);
    auto bounded=e.drainData(5);assert(bounded.size()==32 && e.stats().dataOutputDrops==4);
    e.start(source,origin,6);push(0,iq.size(),origin,6);e.setIgnorePrivacyMute(false);assert(e.drainData(6).empty());
    std::cout<<"PASS: original >32-bit clocks, source/ticket isolation, gap recovery, key/reset/cancel retirement, finite EOF, 32-event IQ queue overflow\n";
}
