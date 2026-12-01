// SPDX-License-Identifier: GPL-3.0-or-later
// Test-only CLI: raw S16LE/48kHz mono discriminator -> slot PCM + metadata.
#include <cstdio>
#include <cstdlib>
#include <cstdint>
#include <string>
#include <vector>
#include "dmr_engine.h"
int main(int argc, char** argv) {
    if(argc<3 || argc>4) {fprintf(stderr,"dmr_probe INPUT.dis OUTPUT_PREFIX [chunk=1]\n");return 2;}
    size_t chunk=argc==4 ? std::stoul(argv[3]) : 1;
    if(chunk==0 || chunk>zare::DmrEngine::MaxInput)return 2;
    FILE* in=fopen(argv[1],"rb");if(!in)return 3;
    FILE* audio[2];
    for(int s=0;s<2;s++)audio[s]=fopen((std::string(argv[2])+".slot"+std::to_string(s+1)+".s16").c_str(),"wb");
    if(!audio[0]||!audio[1])return 3;
    FILE* events=fopen((std::string(argv[2])+".jsonl").c_str(),"w");if(!events)return 3;
    FILE* ambe=fopen((std::string(argv[2])+".ambe.csv").c_str(),"w");if(!ambe)return 3;
    zare::DmrEngine engine;uint64_t samples=0,output[2]={};unsigned generation[2]={};
    std::vector<int16_t> pcm(chunk);size_t count;
    while((count=fread(pcm.data(),2,chunk,in))) {
        engine.push(pcm.data(),count,samples);samples+=count;
        // Per-sample chunk mode preserves every metadata transition for oracle.
        for(int s=0;s<2;s++) {
            auto info=engine.protocol().slotInfo(s);
            if(info.generation!=generation[s]) {
                generation[s]=info.generation;
                fprintf(events,"{\"sample\":%llu,\"slot\":%d,\"cc\":%d,\"source\":%u,\"target\":%u,\"privacy\":%d,\"valid\":%d,\"lc\":\"",(unsigned long long)samples,s+1,info.colorCode,info.source,info.target,info.privacy,info.valid);
                for(auto b:info.lc)fprintf(events,"%02x",b);
                fprintf(events,"\",\"raw\":\"");
                for(int bit=0;bit<128;++bit)fprintf(events,"%d",engine.protocol().rawLc()[bit]);
                fprintf(events,"\"}\n");
            }
        }
        for(auto& frame:engine.drain()) {
            if(frame.slot==2) {
                for(auto b:frame.encoded)fprintf(ambe,"%02x",b);
                for(auto b:frame.parameters)fprintf(ambe,",%d",b);
                fprintf(ambe,",%d\n",frame.corrections);
            }
            fwrite(frame.pcm.data(),2,160,audio[frame.slot-1]);++output[frame.slot-1];
        }
    }
    engine.finish();fclose(ambe);fclose(events);fclose(in);for(auto f:audio)fclose(f);
    auto c=engine.stats();
    printf("{\"samples\":%llu,\"frames\":%llu,\"output1\":%llu,\"output2\":%llu,\"suppressed\":%llu,\"concealed\":%llu,\"crc_fail\":%llu,\"signaling_fail\":%llu,\"output_drop\":%llu}\n",(unsigned long long)c.samples,(unsigned long long)c.frames,(unsigned long long)output[0],(unsigned long long)output[1],(unsigned long long)c.suppressed,(unsigned long long)c.concealed,(unsigned long long)c.crcFailures,(unsigned long long)c.signalingFailures,(unsigned long long)c.audioDrops);
}
