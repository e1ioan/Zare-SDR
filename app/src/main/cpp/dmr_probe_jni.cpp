// SPDX-License-Identifier: GPL-3.0-or-later
// Headless qualification adapter only. Invoked by instrumentation off UI thread.
#include <jni.h>
#include <unistd.h>
#include <cstdio>
#include <stdexcept>
#include <sys/stat.h>
#include <time.h>
#include <string>
#include <vector>
#include "dmr_engine.h"
namespace {
FILE* openDuplicate(int fd, const char* mode) {
    const int owned = dup(fd);
    if (owned < 0) return nullptr;
    FILE* result = fdopen(owned, mode);
    if (!result) close(owned);
    return result;
}
}

extern "C" JNIEXPORT jstring JNICALL
Java_dev_carpathian_sdr_NativeDmrProbe_run(JNIEnv* env,jobject,jint inputFd,jint slot1Fd,jint slot2Fd) {
    FILE* input=openDuplicate(inputFd,"rb");
    FILE* out[2]={openDuplicate(slot1Fd,"wb"),openDuplicate(slot2Fd,"wb")};
    if(!input || !out[0] || !out[1]) {
        if(input)fclose(input);for(auto f:out)if(f)fclose(f);
        return env->NewStringUTF("{\"error\":\"opening supplied descriptors\"}");
    }
    std::string result;
    auto nanos=[](clockid_t id) { struct timespec ts{};clock_gettime(id,&ts);return (uint64_t)ts.tv_sec*1000000000ULL+ts.tv_nsec; };
    auto wallStart=nanos(CLOCK_MONOTONIC),cpuStart=nanos(CLOCK_THREAD_CPUTIME_ID);
    try {
        struct stat file{};
        if(fstat(inputFd,&file)!=0 || file.st_size<=0 || file.st_size%2 || file.st_size>48000LL*2*600)
            throw std::runtime_error("invalid discriminator fixture length");
        zare::DmrEngine engine;int16_t pcm[4096];uint64_t first=0,frames[2]={};size_t count;
        unsigned int source=0,target=0;int cc=-1,slot=0;bool io=true;
        while((count=fread(pcm,2,4096,input))) {
            if(first+count>48000ULL*600)throw std::runtime_error("fixture exceeds 10 minutes");
            engine.push(pcm,count,first);first+=count;
            for(auto& f:engine.drain()) {
                io=io && fwrite(f.pcm.data(),2,160,out[f.slot-1])==160;
                ++frames[f.slot-1];source=f.source;target=f.target;cc=f.color;slot=f.slot;
            }
        }
        if(ferror(input)||!io)throw std::runtime_error("fixture or output I/O error");
        engine.finish();auto s=engine.stats();char json[1536];
        auto wall=nanos(CLOCK_MONOTONIC)-wallStart,cpu=nanos(CLOCK_THREAD_CPUTIME_ID)-cpuStart;
        snprintf(json,sizeof(json),"{\"stage\":\"headless discriminator only\",\"inputRate\":48000,\"outputRate\":8000,\"inputSamples\":%llu,\"slot1Frames\":%llu,\"slot2Frames\":%llu,\"lastSlot\":%d,\"source\":%u,\"destination\":%u,\"colorCode\":%d,\"suppressed\":%llu,\"concealed\":%llu,\"outputDrops\":%llu,\"crcFailures\":%llu,\"wallNanos\":%llu,\"cpuNanos\":%llu,\"wallInputRatio\":%.6f,\"cpuInputRatio\":%.6f}",
        (unsigned long long)first,(unsigned long long)frames[0],(unsigned long long)frames[1],slot,source,target,cc,(unsigned long long)s.suppressed,(unsigned long long)s.concealed,(unsigned long long)s.audioDrops,(unsigned long long)s.crcFailures,(unsigned long long)wall,(unsigned long long)cpu,first?wall*48000.0/first/1e9:0,first?cpu*48000.0/first/1e9:0);
        result=json;
    }catch(const std::exception& e) { result="{\"error\":\"DMR qualification failed\"}"; }
    fclose(input);for(auto f:out)fclose(f);
    return env->NewStringUTF(result.c_str());
}
