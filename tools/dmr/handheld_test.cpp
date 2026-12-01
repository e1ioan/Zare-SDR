// SPDX-License-Identifier: GPL-3.0-or-later
#include "dmr_engine.h"
#include <cassert>
#include <cstdio>
#include <string>
#include <fstream>
#include <sstream>
#include <vector>
#include <cmath>
#ifdef NDEBUG
#error Assertions required
#endif
int main(int argc,char**argv) {
    assert(argc==5 || argc==6);
    std::string mode=argv[2];const bool protect=mode.find("protected")!=std::string::npos || mode.find("pi-only")!=std::string::npos || mode.find("so-only")!=std::string::npos;
    const bool invalid=mode.find("unknown")!=std::string::npos || mode.find("corrupt")!=std::string::npos || mode.find("parity4")!=std::string::npos || mode.find("badcrc")!=std::string::npos;
    const bool late=argc==6 && std::string(argv[5])=="--late";
    const bool bypass=argc==6 && std::string(argv[5])=="--ignore-privacy";
    const bool repeater=mode.rfind("repeater-",0)==0;
    const bool direct=mode.find("direct")!=std::string::npos, slot2=mode.find("slot2")!=std::string::npos;
    const int logical=(repeater || (direct&&slot2))?2:1;const int expectedKind=repeater?0:(direct?2:1);
    const bool known=repeater || direct;
    std::vector<std::vector<int>> truth;
    if(std::string(argv[3])!="-") {
        std::ifstream t(argv[3]);std::string line;
        while(std::getline(t,line)){std::stringstream row(line);std::string item;std::getline(row,item,',');std::vector<int> fields;while(std::getline(row,item,','))fields.push_back(std::stoi(item));truth.push_back(fields);}
        assert(truth.size()>=432);
    }
    std::string prefix=argv[4];FILE* in=fopen(argv[1],"rb"),*csv=fopen((prefix+".ambe.csv").c_str(),"w"),*audio=fopen((prefix+".s16").c_str(),"wb");assert(in&&csv&&audio);
    zare::DmrEngine e;e.setIgnorePrivacyMute(bypass);
    const uint64_t skip=late?50000:0;assert(fseek(in,long(skip*2),SEEK_SET)==0);
    std::vector<int16_t> pcm(240);size_t n;uint64_t index=skip,frames=0,unreliable=0,exact=0,changed=0,previousTruth=0,previousCall=0,previousPcm=0;long double energy=0;
    while((n=fread(pcm.data(),2,pcm.size(),in))) {
        e.push(pcm.data(),n,index);index+=n;
        for(auto& f:e.drain()) {
            if(repeater && f.slot==1) {assert(f.source==123001 && f.target==91 && f.color==4 && f.inputKind==0 && f.slotKnown);continue;}
            assert(f.slot==logical && f.slotKnown==known && f.inputKind==expectedKind);
            assert(f.source==234002 && f.target==92 && f.color==4 && f.group);
            assert(f.inputSample<index);
            if(f.call==previousCall && f.pcmIndex!=previousPcm+160) {
                assert(mode.find("color-jump")!=std::string::npos);
                assert(previousPcm==195*160 && f.pcmIndex==198*160);
            }
            previousCall=f.call;previousPcm=f.pcmIndex;
            assert((f.privacy==1 && f.privacyOverride)==(protect&&bypass));
            if(!truth.empty()) {
                assert(f.call==1);
                // Expected AMBE position comes from the generated source clock,
                // not output count: a rejected LC may withhold an entire SF.
                const uint64_t start=4800+(slot2?1440:0);
                assert(f.inputSample>=start);
                const uint64_t burst=(f.inputSample-start)/2880;
                const int phase=int((f.inputSample-start)%2880);
                const int frame=phase<1024?0:(phase<1289?1:2);
                const uint64_t sourceFrame=burst*3+frame;
                assert(sourceFrame<432 && (!frames || sourceFrame>previousTruth));
                previousTruth=sourceFrame;
                const auto& expected=truth.at(sourceFrame);
                if(expected[9]<=3 && f.corrections<=3) {
                    bool match=true;for(int b=0;b<9;++b)match&=f.parameters[b]==expected[b];
                    if(match)++exact;else ++changed;
                } else ++unreliable;
            }
            for(auto b:f.encoded)fprintf(csv,"%02x",b);
            for(auto b:f.parameters)fprintf(csv,",%d",b);fprintf(csv,",%d\n",f.corrections);
            fwrite(f.pcm.data(),2,160,audio);
            for(auto p:f.pcm)energy+=static_cast<long double>(p)*p;
            ++frames;
        }
    }
    fclose(in);fclose(csv);fclose(audio);e.finish();
    if(invalid || (protect&&!bypass))assert(frames==0);else if(late)assert(frames>300 && frames<400);else assert(frames==((repeater || slot2)?431:432)-(mode.find("color-jump")!=std::string::npos?2:0));
    if(!truth.empty()){
        // Qualification bound is explicit: imperfect synthetic burst demodulation
        // must be reported, not mistaken for captured-RF or listening acceptance.
        assert(exact>=420 && changed<=10 && unreliable==2 && energy>1000000);
    }
    printf("%s: frames=%llu kind=%d slotKnown=%d logicalSlot=%d protected=%d bypass=%d unreliable=%llu truthExact=%llu truthChanged=%llu PCM/identity/clock checks passed\n",mode.c_str(),(unsigned long long)frames,expectedKind,known,logical,protect,bypass,(unsigned long long)unreliable,(unsigned long long)exact,(unsigned long long)changed);
}
