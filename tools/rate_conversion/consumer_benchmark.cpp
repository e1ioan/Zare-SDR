// SPDX-License-Identifier: GPL-3.0-or-later
// Compile against each tree independently. Thread CPU, generated normalized IQ only.
#include "am_coarse.h"
#include "consumers/ais_channelizer.h"
#include "consumers/rs41_discriminator.h"
#include "consumers/ism_envelope.h"
#include "dmr_iq_frontend.h"
#include <iostream>
#include <random>
#include <time.h>
#include <cstdlib>
#include <new>
#include <memory>
namespace {
bool probe=false; size_t bytes=0,allocs=0;
volatile double checksum=0;
uint64_t cpu(){timespec t{};clock_gettime(CLOCK_THREAD_CPUTIME_ID,&t);return uint64_t(t.tv_sec)*1000000000+t.tv_nsec;}
template<class T,class Factory,class Block> void measure(const char* name,int rate,Factory make,Block block){
 bytes=allocs=0;probe=true;const auto begin=cpu();auto instance=make();const auto cost=cpu()-begin;probe=false;
 const auto memory=bytes;for(int i=0;i<2;++i)block(*instance);
 allocs=0;probe=true;const auto start=cpu();uint64_t worst=0;
 for(int i=0;i<32;++i){const auto b=cpu();block(*instance);worst=std::max(worst,cpu()-b);}
 const auto time=cpu()-start;probe=false;
 if(allocs)std::abort();
 std::cout<<name<<','<<rate<<','<<cost<<','<<memory<<','<<time/1e9/(32.*16384/rate)<<','<<worst<<','<<allocs<<'\n';
}
}
void* operator new(std::size_t n){if(probe){bytes+=n;++allocs;}if(auto p=std::malloc(n))return p;throw std::bad_alloc();}
void* operator new[](std::size_t n){return ::operator new(n);}
void operator delete(void* p)noexcept{std::free(p);}void operator delete[](void* p)noexcept{std::free(p);}
void operator delete(void* p,std::size_t)noexcept{std::free(p);}void operator delete[](void* p,std::size_t)noexcept{std::free(p);}
int main(){
 std::vector<std::complex<float>> values(16384);std::mt19937 random(7272);
 for(auto& x:values)x={float(int(random()%65536)-32768)/32768,float(int(random()%65536)-32768)/32768};
 std::cout<<"profile,input,construction_cpu_ns,instance_allocated_bytes,cpu_per_input_s,worst_16384_ns,steady_allocations\n";
 for(int rate:{1024000,2048000,2000000,5120000}){
  measure<sdr::AmCoarse>("vfo-coarse",rate,[&]{return std::make_unique<sdr::AmCoarse>(rate);},[&](auto& p){std::complex<float> y;for(auto x:values)if(p.push(x,y))checksum+=y.real();});
  uint64_t first=0;
  measure<zare::DmrIqFrontend>("dmr-frontend",rate,[&]{return std::make_unique<zare::DmrIqFrontend>(zare::DmrIqSource{"float","bench",rate,433000000,433100000,{}});},[&](auto& p){auto out=p.processCf32(values.data(),values.size(),first);first+=values.size();if(out.count)checksum+=out.pcm[out.count-1];});
  if(rate==5120000)continue;
  measure<sdr::ais_detail::Bank>("ais-bank",rate,[&]{return std::make_unique<sdr::ais_detail::Bank>(rate,162000000);},[&](auto& p){p.beginBlock();int n=0;for(auto x:values)p.push(x.real(),x.imag(),n++);checksum+=p.channels[0].count;});
  measure<sdr::rs41_detail::Discriminator>("rs41",rate,[&]{return std::make_unique<sdr::rs41_detail::Discriminator>(rate);},[&](auto& p){double y;for(auto x:values)if(p.push(x.real(),x.imag(),y))checksum+=y;});
  measure<sdr::ism_detail::Envelope>("ism",rate,[&]{return std::make_unique<sdr::ism_detail::Envelope>(rate);},[&](auto& p){sdr::ism_detail::PulseBatch batch;int n=0;for(auto x:values){p.push(x.real(),x.imag(),first++,n++,batch);}checksum+=batch.count;});
 }
}
