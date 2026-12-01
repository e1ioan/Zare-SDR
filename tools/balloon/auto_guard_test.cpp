// SPDX-License-Identifier: GPL-3.0-or-later
#include "../../app/src/main/cpp/consumers/wenet_pool_consumer.h"
#include <fstream>
#include <cassert>
#include <iostream>
#include <cstdlib>
#include <new>
static bool processing=false;
#ifdef CHECK_ALLOCATIONS
extern "C" {
void* __real_malloc(size_t);void* __real_calloc(size_t,size_t);void* __real_realloc(void*,size_t);
void* __wrap_malloc(size_t n){assert(!processing);return __real_malloc(n);}
void* __wrap_calloc(size_t n,size_t s){assert(!processing);return __real_calloc(n,s);}
void* __wrap_realloc(void* p,size_t n){assert(!processing);return __real_realloc(p,n);}
}
void* operator new(size_t n){assert(!processing);if(auto p=__real_malloc(n))return p;throw std::bad_alloc();}
void* operator new[](size_t n){return ::operator new(n);}
void operator delete(void* p) noexcept {std::free(p);}void operator delete[](void* p) noexcept {std::free(p);}
void operator delete(void* p,size_t) noexcept {std::free(p);}void operator delete[](void* p,size_t) noexcept {std::free(p);}
#endif
using namespace sdr;
int main(int argc,char**argv){
    assert(argc==5);const uint32_t rate=std::stoul(argv[1]);const int expected=std::stoi(argv[2]);
    WenetPoolConsumer c({balloon::WenetProfile::Auto,rate,0,double(rate)},434000000,2);
    BlockMeta m;m.sampleRate=rate;m.centerHz=434000000;m.generation=1;m.first=0;c.reconfigure(m);
    std::array<cf32,4096> iq{};WenetPoolBatch b;uint64_t lastVerified=0;
    auto consume=[&](){processing=true;c.process(iq.data(),m);processing=false;assert(c.read(b));m.first+=m.count;};
    auto feed=[&](const char* name){
        uint64_t packets=0;std::ifstream in(name,std::ios::binary);assert(in.good());
        while(in.read(reinterpret_cast<char*>(iq.data()),sizeof(iq)) || in.gcount()) {
            m.count=in.gcount()/sizeof(cf32);consume();
            for(uint32_t i=0;i<b.count;++i){++packets;lastVerified=b.packets[i].throughSample;assert(b.profiles[i]==expected);}
            if(expected<0)assert(b.selected==-1 && !b.verifiedLock && b.activeMask==7);
        }
        return packets;
    };
    const auto count=feed(argv[3]);
    if(expected<0){assert(!count);std::cout<<"PASS invalid/sync-only cannot acquire; no hot-path allocations\n";return 0;}
    assert(count && b.selected==expected);
    // CRC-invalid/sync-only tail must not refresh a valid lock.
    const auto last=lastVerified;assert(feed(argv[4])==0);assert(lastVerified==last);
    const auto deadline=last+uint64_t(rate)*120;assert(m.first<deadline-4096);
    auto old=c.epoch();processing=true;c.gap({1,1,SampleRange{m.first,deadline-4096},0,{},{},false});processing=false;
    assert(!c.current(old));iq.fill({0,0});m.first=deadline-4096;m.count=4095;consume();
    assert(b.selected==expected && b.verifiedLock); // sample before deadline
    for(int i=0;i<20;++i)assert(!c.read(b)); // paused/empty reader is not input time
    m.count=1;consume();assert(b.selected==-1 && b.activeMask==7 && !b.verifiedLock);
    assert(feed(argv[3])==count && b.selected==expected); // all first/winner packets once after rediscovery
    old=c.epoch();++m.generation;processing=true;c.reconfigure(m);processing=false;assert(!c.current(old));
    iq.fill({0,0});m.count=4096;consume();assert(b.selected==-1);
    old=c.epoch();c.retire();assert(!c.current(old));assert(!c.read(b));
    std::cout<<"PASS acquisition/reacquisition; invalid tail does not refresh; exact 120 input seconds; pause; stale epoch/source/cancel; no hot-path allocations; packets="<<count<<"\n";
}
