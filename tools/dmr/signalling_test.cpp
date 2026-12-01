// SPDX-License-Identifier: GPL-3.0-or-later
#include "dmr_signalling.h"
#include <cassert>
#include <cstdio>

namespace {
using zare::DmrSignalling;
void burst(DmrSignalling& state,const char (&hex)[50],int type,int slot,int cc,
           int input,uint64_t at,int flip=-1) {
    uint8_t bits[196]{};
    for (int i=0;i<196;++i) {
        const char c=hex[i/4];
        const int nibble=c<='9'?c-'0':c-'a'+10;
        bits[i]=(nibble>>(3-i%4))&1;
    }
    if (flip>=0) bits[flip]^=1;
    state.burst(bits,type,slot,cc,input,at);
}
void shortLc(DmrSignalling& s,const std::array<unsigned,4>& bits,
             uint64_t start,int missing=-1,int slip=-1) {
    const int lcss[]={1,3,3,2};
    for(int i=0;i<4;++i) {
        if(i==missing) continue;
        s.cach(lcss[i],(i&1)^(i==slip),bits[i],start+i*1440);
    }
}
}
int main() {
    // Systematic BPTC(196,96) encoded in air order. Independent payloads
    // are D.2 idle fill and preamble BD00C00300010C0018CD plus masked CRC.
    constexpr char idle[]="53c25eaba8671dc7383bd9363f6e465171b48ca6d4fc610b4";
    constexpr char pre[]="401944f38a141ee4090944d213a21580fc81e6401d1029033";
    constexpr char bad[]="401844f18a1c1ef4091944d213221580ec81c6401d1029023";
    DmrSignalling s;
    burst(s,idle,9,0,1,1,5);
    burst(s,pre,9,0,1,0,9);
    burst(s,idle,9,-1,1,0,12);
    assert(s.idle.color==-1);
    burst(s,idle,9,0,1,0,100,67);
    burst(s,idle,9,1,1,0,1540);
    assert(s.idle.slotMask==3 && s.idle.count[0]==1 && s.idle.count[1]==1);
    burst(s,idle,9,1,1,0,4420);
    assert(s.idle.slotMask==2);
    burst(s,idle,9,0,3,0,5860);
    assert(s.idle.color==3 && s.idle.count[1]==0);
    burst(s,idle,9,1,3,0,18000);
    assert(s.idle.first==18000 && s.idle.slotMask==2);
    burst(s,bad,3,0,1,0,20000);
    assert(s.control.count==0);
    burst(s,pre,3,1,4,0,22000,69);
    assert(s.control.count==1 && s.control.color==4 && s.control.slot==2);
    assert(s.control.bytes[0]==0xbd && s.control.bytes[11]==0x45);
    burst(s,pre,3,0,4,1,25000);
    assert(s.control.count==2 && s.control.slot==-1);
    const std::array<unsigned,4> activity{0x619,0x8d4e,0x9b65,0x90f0};
    const std::array<unsigned,4> badCrc{0x619,0x8d4e,0x9b7d,0x93f3};
    shortLc(s,badCrc,0);
    shortLc(s,activity,10000,2);
    shortLc(s,activity,20000,-1,2);
    s.cach(1,0,activity[0],30000);
    s.cach(3,1,activity[1],40000);
    s.cach(3,0,activity[2],41440);
    s.cach(2,1,activity[3],42880);
    assert(!s.shortLc.count);
    shortLc(s,activity,50000);
    assert(s.shortLc.count==1 && s.shortLc.value==0x1891234);
    for(int i=0;i<68;++i) {
        auto damaged=activity;damaged[i/17]^=1u<<(i%17);
        shortLc(s,damaged,60000+i*6000);
        assert(s.shortLc.count==uint64_t(2+i) && s.shortLc.value==0x1891234);
    }
    auto badParity=activity;
    badParity[0]^=(1u<<13)|(1u<<9); // two different parity columns
    shortLc(s,badParity,500000);
    assert(s.shortLc.count==69);
    puts("PASS idle fill, slot and colour isolation, CSBK BPTC/CRC, nonzero Short LC, 68 single-bit repairs, bad CRC/parity, skipped fragment, wrong slot and gap");
}
