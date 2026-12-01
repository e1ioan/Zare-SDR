// SPDX-License-Identifier: GPL-3.0-or-later
// External MMDVM Hamming encoder; no MMDVM code linked in the app.
#include "dmr_bptc.h"
#include "Hamming.h"
#include <array>
#include <cassert>
#include <iostream>
#include <random>
int main() {
    zare::DmrBptc code;
    std::array<unsigned char,128> word{},rx{};
    // All 2048 row words must agree with the independent MMDVM encoder.
    for(unsigned value=0;value<2048;++value) {
        word.fill(0);
        for(unsigned row=0;row<7;++row) {
            bool bits[16]={};
            for(unsigned b=0;b<11;++b)bits[b]=((value+row*37)%2048>>b)&1;
            CHamming::encode16114(bits);
            for(unsigned col=0;col<16;++col){word[row*16+col]=bits[col];word[112+col]^=bits[col];}
        }
        rx=word;assert(code.correct(rx.data()) && rx==word);
    }
    uint64_t corrected=0;
    auto check=[&](int a,int b,int c) {
        rx=word;if(a>=0)rx[a]^=1;if(b>=0)rx[b]^=1;if(c>=0)rx[c]^=1;
        assert(code.correct(rx.data()) && rx==word);++corrected;
    };
    check(-1,-1,-1);
    for(int a=0;a<128;++a){check(a,-1,-1);
        for(int b=a+1;b<128;++b){check(a,b,-1);
            for(int c=b+1;c<128;++c)check(a,b,c);
        }
    }
    // Distance-eight code: four errors must be rejected by radius-three helper,
    // unchanged on failure. Include four in one row and dispersed patterns.
    unsigned rejected=0;
    for(unsigned row=0;row<8;++row)for(unsigned col=0;col<13;++col){
        rx=word;for(unsigned k=0;k<4;++k)rx[row*16+col+k]^=1;
        auto before=rx;assert(!code.correct(rx.data()) && rx==before);++rejected;
    }
    std::mt19937 rng(0x12877);
    for(unsigned n=0;n<10000;++n){
        std::array<unsigned,4> pos{};
        for(unsigned j=0;j<4;++j){bool duplicate;do {pos[j]=rng()%128;duplicate=false;for(unsigned k=0;k<j;++k)duplicate|=pos[j]==pos[k];}while(duplicate);}
        rx=word;for(auto p:pos)rx[p]^=1;auto before=rx;
        assert(!code.correct(rx.data()) && rx==before);++rejected;
    }
    std::cout<<"PASS independent row words=2048; exhaustive <=3-bit patterns="<<corrected<<"; four-bit rejects="<<rejected<<"\n";
}
