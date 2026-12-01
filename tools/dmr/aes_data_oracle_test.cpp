// SPDX-License-Identifier: GPL-3.0-or-later
// External MMDVMHost encoder oracle; no Zare encoder used.
#include "BPTC19696.h"
#include "CRC.h"
#include "dmr_privacy.h"
#include <cassert>
#include <iostream>
#include <random>
int main() {
    CBPTC19696 encoder;std::mt19937 rng(41397);size_t cases=0;
    for(int n=0;n<64;++n) {
        std::array<uint8_t,12> p{};for(auto& b:p)b=rng();
        p[0]=n%3==0?0x21:(n%3==1?0x24:0x25);p[1]=0x10;CCRC::addCCITT162(p.data(),12);p[10]^=0x69;p[11]^=0x69;
        unsigned char burst[33]={};encoder.encode(p.data(),burst);
        uint8_t air[196];for(int i=0;i<196;++i){int pos=i<98?i:i+68;air[i]=(burst[pos/8]>>(7-pos%8))&1;}
        for(int flip=-1;flip<196;++flip) {
            if(flip>=0)air[flip]^=1;
            std::array<uint8_t,12> actual{};assert(zare::dmrDataPayload(air,actual));assert(p==actual);
            zare::DmrPrivacyHeader h;assert(zare::dmrPrivacyHeader(actual,h));assert(zare::dmrKeyBytes(h.algorithm)>0);assert(h.keyId==p[2]);++cases;
            if(flip>=0)air[flip]^=1;
        }
        p[11]^=1;zare::DmrPrivacyHeader h;assert(!zare::dmrAesHeader(p,h));assert(!h.valid);
    }
    std::cout<<cases<<" independent BPTC and masked PI CRC checks passed\n";
}
