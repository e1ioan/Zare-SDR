// SPDX-License-Identifier: GPL-3.0-or-later
#include "dmr_iq.h"
#include <cstdio>
#include <cstdlib>
#include <string>
#include <chrono>
#include <time.h>
int main(int argc,char**argv) {
    if(argc!=6 && argc!=7) {std::fprintf(stderr,"dmr_iq_probe input.cu8 rate offset output-prefix chunk-complex [hardware-center-Hz]\n");return 2;}
    int rate=std::stoi(argv[2]);int64_t offset=std::stoll(argv[3]);size_t chunk=std::stoul(argv[5]);
    if(!chunk || chunk>16384)return 2;
    FILE* in=fopen(argv[1],"rb");if(!in)return 3;
    std::string prefix=argv[4];FILE* csv=fopen((prefix+".csv").c_str(),"w");if(!csv)return 3;
    const int64_t center=argc==7?std::stoll(argv[6]):433000000;
    zare::DmrIqEngine engine;engine.start({"fixture","source",rate,center,center+offset,{}},0,1);
    std::vector<uint8_t> iq(chunk*2);uint64_t count=0,frames[2]={};size_t n;
    timespec cpuStart{};clock_gettime(CLOCK_THREAD_CPUTIME_ID,&cpuStart);
    auto start=std::chrono::steady_clock::now();
    while((n=fread(iq.data(),1,iq.size(),in))) {
        if(!engine.push(iq.data(),n,count,1))return 4;count+=n/2;
        for(const auto& a:engine.drain(1)) {
            const auto& f=a.voice;++frames[f.slot-1];
            fprintf(csv,"%d,%u,%u,%d,%llu,%u,%llu,%llu,",f.slot,f.source,f.target,f.color,
                (unsigned long long)a.observedPosition.sample,a.observedPosition.third,
                (unsigned long long)f.call,(unsigned long long)f.pcmIndex);
            for(auto b:f.encoded)fprintf(csv,"%02x",b);
            for(auto b:f.parameters)fprintf(csv,",%d",b);
            uint64_t hash=14695981039346656037ULL;
            for(auto sample:f.pcm)for(auto byte:{uint8_t(sample&255),uint8_t((uint16_t(sample)>>8)&255)}) {hash^=byte;hash*=1099511628211ULL;}
            fprintf(csv,",%d,%llu,%d,%d,%llu\n",f.corrections,(unsigned long long)hash,f.inputKind,int(f.slotKnown),(unsigned long long)f.inputGeneration);
        }
    }
    engine.finish(1);fclose(in);fclose(csv);auto c=engine.stats();auto v=engine.voiceStats();
    double wall=std::chrono::duration<double>(std::chrono::steady_clock::now()-start).count();
    timespec cpuEnd{};clock_gettime(CLOCK_THREAD_CPUTIME_ID,&cpuEnd);
    double cpu=(cpuEnd.tv_sec-cpuStart.tv_sec)+(cpuEnd.tv_nsec-cpuStart.tv_nsec)/1e9;
    printf("{\"complexSamples\":%llu,\"discriminatorSamples\":%llu,\"slot1\":%llu,\"slot2\":%llu,\"outputDrops\":%llu,\"wallInputRatio\":%.6f,\"cpuInputRatio\":%.6f,\"received\":%llu,\"emitted\":%llu,\"withheld\":%llu,\"concealed\":%llu,\"crcFailures\":%llu,\"signalingFailures\":%llu,\"callStarts\":%llu}\n",
      (unsigned long long)c.complexSamples,(unsigned long long)c.discriminatorSamples,
      (unsigned long long)frames[0],(unsigned long long)frames[1],(unsigned long long)c.outputDrops,wall/(double(count)/rate),cpu/(double(count)/rate),(unsigned long long)v.frames,(unsigned long long)v.emitted,
      (unsigned long long)v.suppressed,(unsigned long long)v.concealed,(unsigned long long)v.crcFailures,
      (unsigned long long)v.signalingFailures,(unsigned long long)v.callStarts);
}
