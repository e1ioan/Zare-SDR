// SPDX-License-Identifier: GPL-3.0-or-later
#include "dmr_engine.h"
#include <cassert>
#include <algorithm>
#include <cstdio>
#include <string>
#include <vector>
#ifdef NDEBUG
#error "Protocol assertions must remain enabled"
#endif
int main(int argc,char**argv) {
    if(argc<3 || argc>5)return 2;
    std::string mode=argv[2];uint64_t first=argc>=4?std::stoull(argv[3]):0;
    FILE* in=fopen(argv[1],"rb");assert(in);assert(fseek(in,long(first*2),SEEK_SET)==0);
    zare::DmrEngine engine;
    const bool overridePrivacy=argc==5 && std::string(argv[4])=="--ignore-privacy";
    engine.setIgnorePrivacyMute(overridePrivacy);engine.reset(first);
    std::vector<int16_t> pcm(4096);size_t n;uint64_t slots[2]={},calls[3]={};
    bool transition=mode=="transition", clearSecond=mode=="dual" || mode=="private" || transition;
    const bool protectedSecond=mode=="protected" || mode=="pi-only" || mode=="so-only";
    while((n=fread(pcm.data(),2,pcm.size(),in))) {
        engine.push(pcm.data(),n,first);first+=n;
        for(auto& a:engine.drain()) {
            assert(a.slot==1 || a.slot==2);assert(a.color==4 && a.inputSample<first);
            ++slots[a.slot-1];
            if(a.slot==1) {assert(a.source==123001 && a.target==91 && a.group);continue;}
            if(overridePrivacy && protectedSecond) {
                assert(a.privacy==1 && a.privacyOverride);
                assert(a.source==234002 && a.target==92);
                continue;
            }
            assert(a.privacy==0 && !a.privacyOverride);
            assert(!std::all_of(a.encoded.begin(),a.encoded.end(),[](auto b){return b==0x1B;}));
            assert(a.group==(mode!="private"));
            assert(clearSecond); // no synthesis for PI-only, LC-only, unknown or bad LC
            if(transition) {
                // inputSample is backend observation time, delayed by its symbol
                // filter (35 samples on the trained BS path), not the RF burst end.
                // 100 samples is still well before protected slot 2 starts
                // 1440 samples into the TDMA frame. Marker checks are exact.
                constexpr uint64_t protectedStart=4800+8*17280+100, protectedEnd=4800+16*17280;
                if(a.inputSample>=protectedStart && a.inputSample<protectedEnd)fprintf(stderr,"protected-window output sample=%llu source=%u target=%u call=%llu\n",(unsigned long long)a.inputSample,a.source,a.target,(unsigned long long)a.call);
                assert(a.inputSample<protectedStart || a.inputSample>=protectedEnd);
                if(a.inputSample<protectedStart) {
                    assert(a.source==234002 && a.target==92);calls[0]=a.call;
                }else {
                    assert(a.source==345003 && a.target==93);calls[2]=a.call;
                }
            }else assert(a.source==234002 && a.target==92);
        }
    }
    engine.finish();assert(engine.drain().empty());fclose(in);
    assert(slots[0]>300);
    if(clearSecond || (overridePrivacy && protectedSecond))assert(slots[1]>200);else assert(slots[1]==0);
    if(transition)assert(calls[0] && calls[2] && calls[0]!=calls[2]);
    assert(engine.stats().emitted==slots[0]+slots[1]);
    assert(engine.stats().callStarts>0);
    printf("%s: slot1=%llu slot2=%llu identity/privacy checks passed\n",mode.c_str(),(unsigned long long)slots[0],(unsigned long long)slots[1]);
}
