// SPDX-License-Identifier: GPL-3.0-or-later
#include "dmr_engine.h"
#include <cassert>
#include <cstdio>
#include <string>
#include <vector>
#ifdef NDEBUG
#error Assertions required
#endif
int main(int argc,char**argv) {
    assert(argc>=3 && argc<=5);
    const std::string mode=argv[2];const uint64_t origin=argc>=4?std::stoull(argv[3]):0;
    const bool overridePrivacy=argc==5 && std::string(argv[4])=="--ignore-privacy";
    const bool reset=argc==5 && std::string(argv[4])=="--reset";
    FILE* in=fopen(argv[1],"rb");assert(in);
    zare::DmrEngine e;e.setIgnorePrivacyMute(overridePrivacy);
    std::vector<int16_t> pcm(240);size_t n;uint64_t first=0;
    if(reset) {
        while(first<origin) {
            n=fread(pcm.data(),2,std::min<uint64_t>(pcm.size(),origin-first),in);assert(n);
            e.push(pcm.data(),n,first);first+=n;e.drain();
        }
    }
    e.reset(origin);assert(fseek(in,long(origin*2),SEEK_SET)==0);first=origin;
    std::vector<zare::DmrAudio> output;
    while((n=fread(pcm.data(),2,pcm.size(),in))) {
        e.push(pcm.data(),n,first);first+=n;
        for(auto& f:e.drain()) if(f.slot==2)output.push_back(f);
    }
    fclose(in);e.finish();
    constexpr uint64_t pre=4800,sf=17280;
    const bool transition=mode=="aux-transition", header=mode=="aux-header";
    uint64_t beforeCall=0,afterCall=0;
    for(auto& f:output) {
        assert(f.slot==2 && f.color==4 && f.group);
        const bool after=(transition && f.inputSample>=pre+16*sf) || (header && f.inputSample>=pre+12*sf);
        assert(f.source==(after?345003U:234002U));assert(f.target==(after?93U:92U));
        if(after)afterCall=f.call;else beforeCall=f.call;
        if(mode=="aux-protected") {assert(overridePrivacy && f.privacy==1 && f.privacyOverride);}
        else {assert(f.privacy==0 && !f.privacyOverride);}
        if(transition)assert(f.inputSample<pre+8*sf+100 || f.inputSample>=pre+16*sf);
        if(header)assert(f.inputSample<pre+8*sf+100 || f.inputSample>=pre+12*sf);
        if(mode=="aux-corrupt")for(int base=0;base<24;base+=6)assert(f.inputSample<pre+(base+2)*sf+100 || f.inputSample>=pre+(base+6)*sf);
        if(origin)assert(f.inputSample>=pre+6*sf);
    }
    if(origin)assert(output.size()>200 && output.size()<431);
    else if(mode=="aux-periodic") {
        assert(output.size()==431);
        for(size_t i=1;i<output.size();++i) {
            assert(output[i].call==output[0].call);
            assert(output[i].pcmIndex==output[i-1].pcmIndex+160);
        }
    } else if(mode=="aux-orphan" || (mode=="aux-protected" && !overridePrivacy))assert(output.empty());
    else if(mode=="aux-expire") {assert(output.size()==126);for(auto& f:output)assert(f.inputSample<pre+7*sf+100);}
    else if(mode=="aux-protected")assert(output.size()==431);
    else if(transition)assert(output.size()==287 && beforeCall && afterCall && beforeCall!=afterCall);
    else if(header)assert(output.size()==359 && beforeCall && afterCall && beforeCall!=afterCall);
    else if(mode=="aux-corrupt")assert(output.size()==144);
    else assert(false);
    printf("%s: slot2=%zu origin=%llu override=%d reset=%d bounded identity/privacy/codec continuity passed\n",mode.c_str(),output.size(),(unsigned long long)origin,overridePrivacy,reset);
}
