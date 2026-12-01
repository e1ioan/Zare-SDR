// SPDX-License-Identifier: GPL-3.0-or-later
// Compile separately against exact .73 and migrated trees. Never bundle outputs.
#include "acars_channel_bank.h"
#include <random>
#include <iostream>
#include <fstream>
#include <cassert>
#include <vector>
#include <time.h>
#include <new>
#include <cstdlib>
#include <memory>
using namespace sdr::acars_detail;
namespace {bool probe=false;size_t allocations=0,bytes=0;volatile float sink=0;
uint64_t cpu(){timespec t{};clock_gettime(CLOCK_THREAD_CPUTIME_ID,&t);return uint64_t(t.tv_sec)*1000000000+t.tv_nsec;}
template<class T> void save(std::ostream& o,const T& v){o.write(reinterpret_cast<const char*>(&v),sizeof v);}
std::vector<std::complex<float>> samples(){std::mt19937 r(73);std::vector<std::complex<float>> v(262157);for(size_t n=0;n<v.size();++n)v[n]= n%13 ? std::complex<float>{float(int(r()%65536)-32768)/32768,float(int(r()%65536)-32768)/32768} : std::complex<float>{1e-9f,-1e-8f};return v;}
void dump(const char* path){auto v=samples();std::ofstream out(path,std::ios::binary);
 for(int rate:{1024000,2048000,2000000,5120000})for(int channels:{1,4,8}){
  std::array<int64_t,8> freqs{};for(int c=0;c<channels;++c)freqs[c]=131625000+(c-3)*25000;
  std::vector<std::vector<float>> expected;
  for(int split=0;split<2;++split){ChannelBank bank;bank.reset(rate,131625000,freqs.data(),channels);std::vector<std::vector<float>> actual(channels);
   for(int pass=0;pass<2;++pass){bank.reset(rate,131625000,freqs.data(),channels);
    size_t first=0,block=0;const uint32_t widths[]={1,37,4096,16384,4032};
    while(first<v.size()){auto count=uint32_t(std::min<size_t>(split?widths[block++%5]:16384,v.size()-first));
     for(int c=0;c<channels;++c){float pcm[1024];auto n=bank.process(c,v.data()+first,count,pcm);assert(n<=1024);actual[c].insert(actual[c].end(),pcm,pcm+n);}
     first+=count;
    }
   }
   if(split)assert(actual==expected);else expected=actual;
  }
  for(const auto& a:expected){save(out,a.size());out.write(reinterpret_cast<const char*>(a.data()),a.size()*4);}
 }
 assert(out.good());std::cout<<"PASS all four rates, 1/4/8 channels, offsets, reset/rebase, 1/37/4096/16384/4032 splits and exact finite output\n";
}
void costs(){auto v=samples();std::array<int64_t,8> f{};for(int c=0;c<8;++c)f[c]=131625000+(c-3)*25000;
 std::cout<<"rate,construction_cpu_ns,allocated_bytes,instance_bytes,cpu_per_input_s,worst_16384_cpu_ns,steady_allocations\n";
 for(int rate:{1024000,2048000,2000000,5120000}){bytes=0;probe=true;auto start=cpu();auto p=std::make_unique<ChannelBank>();p->reset(rate,131625000,f.data(),8);auto cost=cpu()-start;probe=false;auto memory=bytes;float out[1024];
  for(int c=0;c<8;++c)p->process(c,v.data(),16384,out);
  allocations=0;probe=true;start=cpu();uint64_t worst=0;
  for(int block=0;block<32;++block){auto tick=cpu();for(int c=0;c<8;++c){auto n=p->process(c,v.data(),16384,out);if(n)sink=out[n-1];}worst=std::max(worst,cpu()-tick);}
  auto elapsed=cpu()-start;p->reset(rate,131625000,f.data(),8);probe=false;assert(!allocations);
  std::cout<<rate<<','<<cost<<','<<memory<<','<<sizeof(ChannelBank)<<','<<elapsed/1e9/(32.*16384/rate)<<','<<worst<<','<<allocations<<'\n';
 }
}
}
void* operator new(size_t n){if(probe){++allocations;bytes+=n;}if(auto p=std::malloc(n))return p;throw std::bad_alloc();}
void* operator new[](size_t n){return ::operator new(n);}void operator delete(void* p)noexcept{std::free(p);}void operator delete[](void* p)noexcept{std::free(p);}void operator delete(void* p,size_t)noexcept{std::free(p);}void operator delete[](void* p,size_t)noexcept{std::free(p);}
int main(int argc,char** argv){assert(argc>=2);if(std::string(argv[1])=="--dump"){assert(argc==3);dump(argv[2]);}else if(std::string(argv[1])=="--benchmark")costs();else return 2;}
