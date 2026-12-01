// SPDX-License-Identifier: GPL-3.0-or-later
#include "dmr_privacy.h"
#include "dmr_framing.h"
#include <algorithm>
extern "C" {
void zare_aes128_block(const uint8_t*,uint8_t*);
void zare_aes256_block(const uint8_t*,uint8_t*);
void zare_aes128_stream(const uint8_t*,uint8_t*,uint8_t*,size_t);
void zare_aes256_stream(const uint8_t*,uint8_t*,uint8_t*,size_t);
}
namespace zare {
void wipe(void* p,size_t n) { volatile uint8_t* b=static_cast<volatile uint8_t*>(p);while(n--)*b++=0; }
bool dmrDataPayload(const uint8_t (&air)[196],std::array<uint8_t,12>& out) {
    return framing::dmrDataPayload(air,out);
}
uint16_t dmrDataCrc(const uint8_t* p,size_t n) { return framing::dmrDataCrc(p,n); }
bool dmrPrivacyHeader(const std::array<uint8_t,12>& p,DmrPrivacyHeader& out) {
    out={};
    if((uint16_t(p[10])<<8|p[11])!=(dmrDataCrc(p.data(),10)^0x6969))return false;
    out.mi=(uint32_t(p[3])<<24)|(uint32_t(p[4])<<16)|(uint32_t(p[5])<<8)|p[6];
    out.target=(uint32_t(p[7])<<16)|(uint32_t(p[8])<<8)|p[9];
    out.keyId=p[2];out.algorithm=p[0];out.manufacturer=p[1];out.valid=out.target!=0;return out.valid;
}
size_t dmrAesKeyBytes(int algorithm) {return algorithm==0x24?16:(algorithm==0x25?32:0);}
size_t dmrKeyBytes(int algorithm) {return algorithm==0x21?5:dmrAesKeyBytes(algorithm);}
// Every 20 ms frame starts at the MSB of the same 48-bit mask. AMBE bit 48
// and the four bits at positions 8 through 11 stay clear. See THIRD_PARTY.md.
void applyMotorolaBasicPrivacy(char (&bits)[49], const uint8_t* key) {
    const unsigned word = (unsigned(key[0]) << 8) | key[1];
    for (unsigned i = 0; i < 48; ++i) {
        if (i < 8 || i >= 12)
            bits[i] ^= (word >> (15 - i % 16)) & 1;
    }
}
uint32_t dmrNextVoiceMi(uint32_t mi,int algorithm) {
    if(algorithm!=0x21)return dmrNextMi(mi);
    // DMRA ARC4 advances a different 32-bit polynomial from AES.
    for(int i=0;i<32;++i)mi=(mi<<1)|(((mi>>31)^(mi>>3)^(mi>>1))&1);
    return mi;
}
bool arc4Keystream(const uint8_t* key,size_t keySize,size_t drop,uint8_t* out,size_t count) {
    if(!key || !out || !keySize || keySize>256 || drop>4096 || count>4096)return false;
    uint8_t state[256];for(int n=0;n<256;++n)state[n]=static_cast<uint8_t>(n);
    unsigned j=0;
    for(unsigned n=0;n<256;++n){j=(j+state[n]+key[n%keySize])&255;std::swap(state[n],state[j]);}
    unsigned i=0;j=0;
    for(size_t n=0;n<drop+count;++n) {
        i=(i+1)&255;j=(j+state[i])&255;std::swap(state[i],state[j]);
        if(n>=drop)out[n-drop]=state[(state[i]+state[j])&255];
    }
    wipe(state,sizeof(state));return true;
}
bool dmrAesHeader(const std::array<uint8_t,12>& p,DmrPrivacyHeader& out) {
    if(!dmrPrivacyHeader(p,out) || !dmrAesKeyBytes(out.algorithm) || out.manufacturer!=0x10) {out={};return false;}
    return true;
}
static uint32_t step(uint32_t mi) { return (mi<<1)|(((mi>>31)^(mi>>21)^(mi>>1)^mi)&1); }
uint32_t dmrNextMi(uint32_t mi) { for(int i=0;i<32;++i)mi=step(mi);return mi; }
std::array<uint8_t,16> dmrAesIv(uint32_t mi) {
    std::array<uint8_t,16> iv{};
    for(int word=0;word<4;++word) {
        for(int b=0;b<4;++b)iv[word*4+b]=mi>>(24-8*b);
        mi=dmrNextMi(mi);
    }
    return iv;
}
void aes128Block(const uint8_t* key,uint8_t* block) {zare_aes128_block(key,block);}
void aes256Block(const uint8_t* key,uint8_t* block) {zare_aes256_block(key,block);}
void DmrVoiceStream::clear() {wipe(stream.data(),stream.size());ready=false;algorithm=-1;}
void DmrVoiceStream::start(uint32_t mi,const uint8_t* key,int algorithm) {
    clear();if(!key || !dmrKeyBytes(algorithm))return;
    this->algorithm=algorithm;
    if(algorithm==0x21) {
        uint8_t combined[9];std::copy_n(key,5,combined);
        for(int i=0;i<4;++i)combined[5+i]=mi>>(24-8*i);
        ready=arc4Keystream(combined,sizeof(combined),256,stream.data(),stream.size());
        wipe(combined,sizeof(combined));return;
    }
    auto iv=dmrAesIv(mi);
    if(algorithm==0x24)zare_aes128_stream(key,iv.data(),stream.data(),stream.size());
    else zare_aes256_stream(key,iv.data(),stream.data(),stream.size());
    wipe(iv.data(),iv.size());ready=true;
}
bool DmrVoiceStream::apply(char* bits,int ordinal) const {
    if(!ready || ordinal<0 || ordinal>=18)return false;
    // Some DMRA transmitters send this exact unencrypted AMBE silence marker.
    // Do not use a broad zero-bit heuristic that could misclassify ciphertext.
    if(algorithm==0x21) {
        constexpr uint64_t silence=0xf801a99f8ce080ULL;bool marker=true;
        for(int i=0;i<49;++i)marker&=(bits[i]==int((silence>>(55-i))&1));
        if(marker)return true; // ordinal remains on-air; never advance by emitted count
    }
    for(int i=0;i<49;++i)bits[i]^=(stream[ordinal*7+i/8]>>(7-i%8))&1;
    return true;
}
}
