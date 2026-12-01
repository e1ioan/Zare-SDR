// SPDX-License-Identifier: GPL-3.0-or-later
// Test only. RFC6229 vectors (see licenses/RFC6229-TEST-VECTORS.txt),
// independently generated OpenSSL RC4 streams and explicit DMR ordinal checks.
#include "dmr_privacy.h"
#include <openssl/evp.h>
#include <openssl/provider.h>
#include <array>
#include <algorithm>
#include <cassert>
#include <cstring>
#include <iostream>
#include <random>
int main() {
    const uint8_t rfcKey[]={1,2,3,4,5};
    const uint8_t v0[]={0xb2,0x39,0x63,0x05,0xf0,0x3d,0xc0,0x27,0xcc,0xc3,0x52,0x4a,0x0a,0x11,0x18,0xa8};
    const uint8_t v256[]={0x1c,0xfc,0xf6,0x2b,0x03,0xed,0xdb,0x64,0x1d,0x77,0xdf,0xcf,0x7f,0x8d,0x8c,0x93};
    const uint8_t v512[]={0x64,0x59,0x84,0x44,0x32,0xa7,0xda,0x92,0x3c,0xfb,0x3e,0xb4,0x98,0x06,0x61,0xf6};
    uint8_t actual[16];
    for(int offset:{0,256,512}) {
        assert(zare::arc4Keystream(rfcKey,5,offset,actual,16));
        assert(!memcmp(actual,offset==0?v0:(offset==256?v256:v512),16));
    }
    assert(!zare::arc4Keystream(rfcKey,0,256,actual,16));
    assert(!zare::arc4Keystream(rfcKey,257,256,actual,16));
    assert(!zare::arc4Keystream(rfcKey,5,4097,actual,16));
    assert(!zare::arc4Keystream(rfcKey,5,256,actual,4097));
    auto provider=OSSL_PROVIDER_load(nullptr,"legacy");assert(provider);
    auto cipher=EVP_CIPHER_fetch(nullptr,"RC4",nullptr);assert(cipher);
    std::mt19937 rng(6229);size_t cases=0;
    for(int trial=0;trial<100;++trial) {
        uint8_t key[9];for(auto& b:key)b=trial==0?0:rng();
        uint32_t mi=(uint32_t(key[5])<<24)|(uint32_t(key[6])<<16)|(uint32_t(key[7])<<8)|key[8];
        auto step=mi;for(int i=0;i<32;++i)step=step*2+__builtin_parity(step&0x8000000aU);
        assert(zare::dmrNextVoiceMi(mi,0x21)==step);
        assert(zare::dmrNextVoiceMi(mi,0x24)==zare::dmrNextMi(mi));
        uint8_t zeros[382]={},expected[382];int n=0;
        auto ctx=EVP_CIPHER_CTX_new();assert(ctx);
        assert(EVP_EncryptInit_ex(ctx,cipher,nullptr,nullptr,nullptr)==1);
        assert(EVP_CIPHER_CTX_set_key_length(ctx,9)==1);
        assert(EVP_EncryptInit_ex(ctx,nullptr,nullptr,key,nullptr)==1);
        assert(EVP_EncryptUpdate(ctx,expected,&n,zeros,382)==1 && n==382);EVP_CIPHER_CTX_free(ctx);
        zare::DmrVoiceStream stream;char bits[49]={};assert(!stream.apply(bits,0));
        stream.start(mi,key,0x21);assert(!stream.apply(bits,-1));assert(!stream.apply(bits,18));
        // Out-of-order/omitted/repeated reads must depend only on the on-air ordinal.
        for(int ordinal:{0,17,3,3,9,1,16,8}) {
            std::fill_n(bits,49,0);assert(stream.apply(bits,ordinal));
            for(int i=0;i<49;++i)assert(bits[i]==((expected[256+ordinal*7+i/8]>>(7-i%8))&1));
            ++cases;
        }
        char silence[49];for(int i=0;i<49;++i)silence[i]=(0xf801a99f8ce080ULL>>(55-i))&1;
        char original[49];memcpy(original,silence,49);assert(stream.apply(silence,7));assert(!memcmp(original,silence,49));
        std::fill_n(bits,49,0);assert(stream.apply(bits,8));for(int i=0;i<49;++i)assert(bits[i]==((expected[256+8*7+i/8]>>(7-i%8))&1));
        stream.clear();assert(!stream.apply(bits,0));stream.start(mi,key,0x26);assert(!stream.apply(bits,0));
    }
    EVP_CIPHER_free(cipher);OSSL_PROVIDER_unload(provider);
    std::cout<<"RFC6229 offsets0/256/512; "<<cases<<" independent OpenSSL key+MI/ordinal checks; silence, bounds and clear PASS\n";
}
