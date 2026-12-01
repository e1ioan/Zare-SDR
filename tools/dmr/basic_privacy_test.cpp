// SPDX-License-Identifier: GPL-3.0-or-later
#include "dmr_engine.h"
extern "C" {
#include "mbelib.h"
}

#include <algorithm>
#include <cassert>
#include <fstream>
#include <iostream>
#include <iterator>
#include <map>
#include <string>

using namespace zare;

namespace {
using At = std::pair<int,uint64_t>;
struct Result {
    std::map<At,DmrAudio> frames;
    bool headerlessCall = false;
    bool appliedCall = false;
};

Result replay(const std::string& file, int word=-1, size_t chunk=317, bool remove=false) {
    std::ifstream input(file, std::ios::binary);
    assert(input);
    DmrEngine engine;
    engine.enableCallEvents();
    if (word >= 0) {
        uint8_t key[]{uint8_t(word >> 8), uint8_t(word)};
        engine.setKey(key, sizeof(key), MotorolaBasicPrivacy, 0);
    }
    Result result;
    bool removed=false;
    std::vector<int16_t> pcm(chunk);
    uint64_t first=0;
    while (input.read(reinterpret_cast<char*>(pcm.data()),chunk*2) || input.gcount()) {
        size_t count=size_t(input.gcount())/2;
        engine.push(pcm.data(),count,first);
        first+=count;
        for (const auto& f:engine.drain()) {
            assert(!removed);
            result.frames.emplace(At{f.slot,f.inputSample},f);
        }
        for (const auto& event:engine.drainEvents()) {
            result.headerlessCall |= event.noAlgorithmHeader && event.privacy==1;
            result.appliedCall |= event.decrypted && event.algorithm==MotorolaBasicPrivacy && event.noAlgorithmHeader;
        }
        if (remove && !removed && result.frames.size()>45) {
            engine.setKey(nullptr,0,-1,-1);
            removed=true;
        }
    }
    engine.finish();
    assert(!remove || removed);
    return result;
}

uint64_t receivedParameters(const DmrAudio& audio) {
    char air[4][24], bits[49];
    DSDcc::DSDDMR::unpackVoice(audio.encoded.data(),air);
    mbe_eccAmbe3600x2450C0(air);
    mbe_demodulateAmbe3600x2450Data(air);
    mbe_eccAmbe3600x2450Data(air,bits);
    uint64_t value=0;
    for (char bit:bits) value=(value<<1)|bit;
    return value;
}

void bitVectors() {
    // Known MSB-first outputs. Pattern starts and ends in one to exercise bit 48.
    constexpr uint64_t clear=0x13579bdf02469ULL;
    const std::pair<unsigned,uint64_t> vectors[]={
        {0x1f00,0x1f001f001f00ULL}, {0xe22d,0xe20de22de22dULL},
        {0x98f6,0x980698f698f6ULL}, {0x1234,0x120412341234ULL},
        {0,0}, {0xffff,0xff0fffffffffULL}
    };
    for (const auto& [word,mask]:vectors) {
        uint8_t key[]{uint8_t(word>>8),uint8_t(word)};
        for (int frame=0;frame<18;++frame) {
            const auto plain=clear ^ unsigned(frame);
            char bits[49]{};
            const auto received=plain^(mask<<1);
            for(int i=0;i<49;++i) bits[i]=(received>>(48-i))&1;
            applyMotorolaBasicPrivacy(bits,key);
            uint64_t actual=0;
            for(char bit:bits) actual=(actual<<1)|bit;
            assert(actual==plain);
        }
    }
}
}
int main(int argc,char** argv) {
    bitVectors();
    if(argc==1) {std::cout<<"BP six known masks, 18 frame phases each passed\n";return 0;}
    assert(argc==2);
    const auto path=std::string(argv[1])+"/";
    const auto clear=replay(path+"clear.dis");
    const auto stillClear=replay(path+"clear.dis",0x1f00);
    assert(clear.frames.size()>=414 && clear.frames.size()==stillClear.frames.size());
    for(const auto& [at,f]:stillClear.frames) {
        assert(!f.decrypted && !f.noAlgorithmHeader && !f.privacy);
        assert(f.pcm==clear.frames.at(at).pcm && f.parameters==clear.frames.at(at).parameters);
    }
    for(const auto& [name,key]:std::map<std::string,int>{{"bp-1",0x1f00},{"bp-42",0xe22d},{"bp-255",0x98f6}}) {
        const auto file=path+name+".dis";
        const auto good=replay(file,key), wrong=replay(file,key^0x10), without=replay(file);
        const auto odd=replay(file,key,1);
        assert(without.frames.empty() && without.headerlessCall && !without.appliedCall);
        assert(good.appliedCall && good.frames.size()>=414 && wrong.frames.size()==good.frames.size());
        assert(odd.frames.size()==good.frames.size());
        for(const auto& [at,f]:good.frames) {
            assert(f.group==(name!="bp-255"));
            assert(f.decrypted && f.privacy==1 && f.noAlgorithmHeader && f.algorithm==MotorolaBasicPrivacy);
            assert(f.parameters==clear.frames.at(at).parameters && f.pcm==clear.frames.at(at).pcm);
            assert(wrong.frames.at(at).parameters!=f.parameters);
            assert(odd.frames.at(at).pcm==f.pcm);
        }
        replay(file,key,317,true);
        std::cout<<name<<" "<<good.frames.size()<<" exact AMBE and PCM frames, no key mute, wrong key divergence, fragmentation and key removal passed\n";
    }
    const auto mobileClear = replay(path+"mobile-clear.dis");
    const auto mobile = replay(path+"bp-42-mobile.dis",0xe22d);
    assert(mobile.appliedCall && mobile.frames.size()>=414);
    assert(replay(path+"bp-42-mobile.dis").frames.empty());
    std::map<uint64_t,DmrAudio> reference;
    for (const auto& [at,f]:mobileClear.frames) reference.emplace(f.pcmIndex,f);
    size_t sameBits=0, samePcm=0, differentReceivedBits=0;
    for (const auto& [at,f]:mobile.frames) {
        assert(!f.slotKnown && f.inputKind==1 && f.noAlgorithmHeader && f.decrypted);
        const auto& ref=reference.at(f.pcmIndex);
        // Check what reached the transform, separately from Zare's output.
        const bool inputMatches = (receivedParameters(f)^receivedParameters(ref)) ==
                                  (0xe20de22de22dULL<<1);
        assert(inputMatches == (f.parameters==ref.parameters));
        differentReceivedBits += !inputMatches;
        sameBits += f.parameters==ref.parameters;
        samePcm += f.pcm==ref.pcm;
    }
    assert(sameBits>400);
    std::cout<<"Mobile measurement: AMBE "<<sameBits<<"/"<<mobile.frames.size()
             <<", PCM "<<samePcm<<"/"<<mobile.frames.size()
             <<", recovered frame pairs differing before descrambling "<<differentReceivedBits<<"\n";
    // Golden generator places the PI only on TS2. TS1 has headerless protected
    // voice in these dual-slot fixtures and must be independently eligible.
    for(auto mode:{"aes","aes128","arc4","unsupported","bad-crc","bad-fec","lost-sync","moto-private-aes","moto-private-bad-crc"}) {
        const auto res=replay(path+mode+".dis",0x1f00);
        for(const auto& [at,f]:res.frames) assert(at.first!=2);
    }
    std::cout<<"Clear voice and enhanced/unsupported/damaged PI isolation passed\n";
}
