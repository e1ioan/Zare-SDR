// SPDX-License-Identifier: GPL-3.0-or-later
// Test-only direct comparison with the build-235 mbelib data API.
#include "dmr_codec.h"
#include <algorithm>
#include <cassert>
#include <cmath>
#include <cstring>
#include <iostream>
#include <random>
#include <stdexcept>
extern "C" {
#include "mbelib.h"
void mbe_setRandomState(unsigned int*);
}

int main() {
    zare::DmrCodec adapter;
    mbe_parms cur{},prev{},enhanced{};
    unsigned seed=1;
    mbe_initMbeParms(&cur,&prev,&enhanced);
    std::mt19937 rng(235);
    size_t erasures=0,concealed=0,tones=0;
    for(unsigned n=0;n<2000;++n) {
        if(n%81==0) {
            adapter.reset();seed=1;
            mbe_initMbeParms(&cur,&prev,&enhanced);
        }
        zare::speech::Unit unit;
        unit.token=1+n/81;unit.ordinal=n%81;
        int first=n%4,total=first+(n/4)%4;
        unit.quality={uint8_t(first),uint8_t(total),false};
        char data[49],error[64]{};
        for(auto& b:data)b=rng()&1;
        if(n%11==0) {
            // Erasure (b0=123), with otherwise arbitrary parameter bits.
            data[0]=data[1]=data[2]=data[3]=data[38]=data[39]=1;data[37]=0;
        }
        const int b0=64*data[0]+32*data[1]+16*data[2]+8*data[3]+4*data[37]+2*data[38]+data[39];
        unit.quality.erasure=b0>=120 && b0<=123;
        if(!unit.quality.erasure)
            for(unsigned i=0;i<49;++i) zare::speech::packBit(unit.bits.data(),i,data[i]);
        float pcm[160];
        mbe_setRandomState(&seed);
        mbe_processAmbe2450Dataf(pcm,&first,&total,error,data,&cur,&prev,&enhanced,3);
        mbe_setRandomState(nullptr);
        auto result=adapter.decode(unit);
        assert(result.token==unit.token && result.ordinal==unit.ordinal);
        const auto expected=std::strchr(error,'E')?zare::speech::Outcome::Erasure:
            (std::strchr(error,'R')||std::strchr(error,'M'))?zare::speech::Outcome::Concealed:
            std::strchr(error,'T')?zare::speech::Outcome::Tone:zare::speech::Outcome::Speech;
        assert(result.outcome==expected);
        erasures+=expected==zare::speech::Outcome::Erasure;
        concealed+=expected==zare::speech::Outcome::Concealed;
        tones+=expected==zare::speech::Outcome::Tone;
        for(unsigned i=0;i<160;++i)
            assert(result.pcm[i]==int16_t(std::clamp(std::isfinite(pcm[i])?pcm[i]*8.0f:0.f,-32760.f,32760.f)));
    }
    assert(erasures && concealed && tones);
    for(int invalid=0;invalid<4;++invalid) {
        zare::speech::Unit unit;
        if(invalid==0)unit.profile=zare::speech::Profile::YsfAmbe2450;
        if(invalid==1)unit.bits[6]=1;
        if(invalid==2)unit.quality={4,4,false};
        if(invalid==3){unit.quality.erasure=true;unit.bits[0]=1;}
        try {adapter.decode(unit);assert(false);}
        catch(const std::invalid_argument&) {}
    }
    std::cout<<"Standalone codec: 2000 exact PCM intervals, "<<erasures<<" erasures, "<<concealed<<" concealed, "<<tones<<" tones\n";
}
