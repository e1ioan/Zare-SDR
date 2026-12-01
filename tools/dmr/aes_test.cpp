// SPDX-License-Identifier: GPL-3.0-or-later
#include "dmr_engine.h"
#include <cassert>
#include <algorithm>
#include <fstream>
#include <iostream>
#include <iterator>
#include <cstring>
#include <string>
int algorithm=0x25;
std::vector<zare::DmrAudio> decode(const char* name,int keyId,bool wrong=false,size_t chunk=256) {
    std::ifstream f(name,std::ios::binary);assert(f.good());
    std::vector<char> bytes((std::istreambuf_iterator<char>(f)),{});
    std::array<uint8_t,32> key{};for(int i=0;i<32;++i)key[i]=i;
    if(wrong)key[0]^=0x80;
    zare::DmrEngine e;if(keyId>=0)e.setKey(key.data(),zare::dmrKeyBytes(algorithm),algorithm,keyId);
    std::vector<zare::DmrAudio> out;uint64_t pos=0;
    while(pos<bytes.size()/2) {
        const auto count=std::min(chunk,bytes.size()/2-pos);
        e.push(reinterpret_cast<int16_t*>(bytes.data())+pos,count,pos);pos+=count;
        for(auto& a:e.drain())out.push_back(a);
    }
    e.finish();auto s=e.stats();
    std::cout<<name<<" key="<<keyId<<" received="<<s.frames<<" emitted="<<s.emitted<<" PI="<<s.privacyHeaders<<" PI rejected="<<s.privacyFailures<<" decrypted="<<s.decrypted<<" withheld="<<s.cryptoWithheld<<"\n";
    return out;
}
void lifecycle(const char* name) {
    std::ifstream f(name,std::ios::binary);std::vector<char> bytes((std::istreambuf_iterator<char>(f)),{});
    uint8_t key[32];for(int i=0;i<32;++i)key[i]=i;
    for(bool gap:{false,true}) {
        zare::DmrEngine e;e.setKey(key,zare::dmrKeyBytes(algorithm),algorithm,7);size_t frames=0,after=0;bool retired=false;
        for(size_t pos=0;pos<bytes.size()/2;) {
            size_t count=std::min(size_t(256),bytes.size()/2-pos);
            e.push(reinterpret_cast<int16_t*>(bytes.data())+pos,count,pos+(retired&&gap?48000:0));pos+=count;
            auto out=e.drain();if(retired)after+=out.size();else frames+=out.size();
            if(!retired && frames>=50) {retired=true;if(!gap)e.setAesKey(nullptr,-1);}
        }
        assert(retired && after==0); // no new PI after retirement: never resume.
    }
    std::cout<<"Key removal and original-sample discontinuity discard crypto context passed\n";
}
int main(int argc,char**argv) {
    if(argc==5)algorithm=std::stoi(argv[4],nullptr,0);
    assert(algorithm==0x21 || algorithm==0x24 || algorithm==0x25);
    // NIST SP800-38A F.1.1 AES128 block, independent of the OFB fixture generator.
    const uint8_t k128[]={0x2b,0x7e,0x15,0x16,0x28,0xae,0xd2,0xa6,0xab,0xf7,0x15,0x88,0x09,0xcf,0x4f,0x3c};
    uint8_t b128[]={0x6b,0xc1,0xbe,0xe2,0x2e,0x40,0x9f,0x96,0xe9,0x3d,0x7e,0x11,0x73,0x93,0x17,0x2a};
    const uint8_t e128[]={0x3a,0xd7,0x7b,0xb4,0x0d,0x7a,0x36,0x60,0xa8,0x9e,0xca,0xf3,0x24,0x66,0xef,0x97};
    zare::aes128Block(k128,b128);assert(std::memcmp(b128,e128,16)==0);
    // NIST SP800-38A F.1.5 AES-256 block vector.
    const uint8_t key[]={0x60,0x3d,0xeb,0x10,0x15,0xca,0x71,0xbe,0x2b,0x73,0xae,0xf0,0x85,0x7d,0x77,0x81,0x1f,0x35,0x2c,0x07,0x3b,0x61,0x08,0xd7,0x2d,0x98,0x10,0xa3,0x09,0x14,0xdf,0xf4};
    uint8_t block[]={0x6b,0xc1,0xbe,0xe2,0x2e,0x40,0x9f,0x96,0xe9,0x3d,0x7e,0x11,0x73,0x93,0x17,0x2a};
    const uint8_t expected[]={0xf3,0xee,0xd1,0xbd,0xb5,0xd2,0xa0,0x3c,0x06,0x4b,0x5a,0x7e,0x3d,0xb1,0x81,0xf8};
    zare::aes256Block(key,block);assert(std::memcmp(block,expected,16)==0);
    zare::DmrAesStream stream;char bits[49]={};assert(!stream.apply(bits,0));stream.start(0x12345678,key);assert(!stream.apply(bits,-1));assert(!stream.apply(bits,18));stream.clear();assert(!stream.apply(bits,0));
    if(argc<3)return 2;
    const std::string mode=argv[2];
    if(mode=="lost-sync") {
        auto frames=decode(argv[1],7);assert(!frames.empty());
        // Three 60ms header pairs, 100ms preamble; SF10 loses its sync.
        for(const auto& f:frames)assert(f.inputSample<4800+6*1440+11*17280);
        std::cout<<"Lost superframe sync does not resume without a new PI passed\n";return 0;
    }
    if(mode=="muted") {assert(decode(argv[1],7).empty());return 0;}
    if(argc!=4 && argc!=5)return 2;
    if(mode=="aes")lifecycle(argv[1]);
    auto clear=decode(argv[3],-1);auto keyed=decode(argv[1],7);
    auto small=decode(argv[1],7,false,1);
    assert(keyed.size()>=414);assert(keyed.size()==small.size());
    const bool mobile=mode=="mobile-observe";
    size_t matched=0,pcmMatches=0;
    for(size_t i=0;i<keyed.size();++i) {
        auto& a=keyed[i];assert(a.decrypted && !a.privacyOverride && a.privacy==1 && a.keyId==7 && a.algorithm==algorithm);
        assert(a.pcm==small[i].pcm && a.inputSample==small[i].inputSample);
        auto found=std::find_if(clear.begin(),clear.end(),[&](const auto& c){return (mobile?c.pcmIndex==a.pcmIndex:c.inputSample==a.inputSample) && c.slot==a.slot;});
        assert(found!=clear.end());if(found->parameters!=a.parameters) {
            std::cerr<<"parameter mismatch index="<<i<<" sample="<<a.inputSample<<" pcmIndex="<<a.pcmIndex<<" corrections="<<a.corrections<<" clear corrections="<<found->corrections<<"\n";
            for(int j=0;j<9;++j)std::cerr<<found->parameters[j]<<":"<<a.parameters[j]<<" ";std::cerr<<"\n";
        }
        if(!mobile) {assert(found->parameters==a.parameters);assert(found->pcm==a.pcm);}
        matched+=found->parameters==a.parameters;pcmMatches+=found->pcm==a.pcm;
    }
    assert(decode(argv[1],-1).empty());assert(decode(argv[1],8).empty());
    auto wrong=decode(argv[1],7,true);assert(wrong.size()==keyed.size());
    size_t changed=0;for(size_t i=0;i<wrong.size();++i)changed+=wrong[i].parameters!=keyed[i].parameters;
    assert(changed>400); // These voice ciphers have NO authentication: wrong key bytes are not detected.
    if(mobile)std::cout<<"MEASUREMENT ONLY: handheld matched AMBE="<<matched<<"/"<<keyed.size()<<" PCM="<<pcmMatches<<"/"<<keyed.size()<<"; NOT exact speech acceptance\n";
    else std::cout<<"NIST AES, EOF/gates/chunking and "<<matched<<" independent encrypted/plain AMBE+PCM comparisons passed\n";
}
