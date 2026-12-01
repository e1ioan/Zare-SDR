// SPDX-License-Identifier: GPL-3.0-or-later
// Test-only independent MMDVMHost RS encoder, not linked into Android.
#include "dmr_calls.h"
#include "RS129.h"
#include <cassert>
#include <iostream>
int main(){
    uint32_t rng=0x12345678;size_t checks=0;
    for(int n=0;n<1000;++n){
        std::array<uint8_t,12> p{};for(auto& b:p){rng=rng*1664525U+1013904223U;b=rng>>24;}
        p[0]=n%2?0:3;p[1]=0;unsigned char parity[4];CRS129::encode(p.data(),9,parity);
        for(int i=0;i<3;++i)p[9+i]=parity[2-i]^0x99;
        assert(zare::dmrTerminator(p));++checks;
        auto header=p;for(int j=9;j<12;++j)header[j]^=0x99^0x96;
        assert(zare::dmrFullLc(header,1));assert(!zare::dmrFullLc(header,2));assert(!zare::dmrFullLc(p,1));
        for(int bit=0;bit<96;++bit){auto bad=p;bad[bit/8]^=1<<(bit%8);assert(!zare::dmrTerminator(bad));++checks;}
        zare::DmrCalls c;c.enabled=true;DSDcc::DSDDMR::SlotInfo i{};
        i.valid=true;i.privacy=1;i.source=(uint32_t(p[6])<<16)|(p[7]<<8)|p[8];i.target=(uint32_t(p[3])<<16)|(p[4]<<8)|p[5];i.colorCode=4;i.group=p[0]==0;i.slotKnown=true;
        c.observe(0,100,i,false,-1);c.drain();
        c.terminator(0,101,5,0,p);assert(c.drain().empty());
        c.terminator(0,102,4,1,p);assert(c.drain().empty());
        c.terminator(0,103,4,0,p);auto end=c.drain();assert(end.size()==1&&end[0].reason==zare::DmrCallReason::Terminator);
        c.terminator(0,104,4,0,p);assert(c.drain().empty());
    }
    std::cout<<checks<<" independent RS terminator integrity cases and 1000 matched lifecycle endings: PASS\n";
}
