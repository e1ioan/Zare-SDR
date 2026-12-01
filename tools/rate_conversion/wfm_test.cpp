// SPDX-License-Identifier: GPL-3.0-or-later
// Compile against independent baseline/current trees; output contains no padding.
#include "wfm.h"
#include "consumers/vfo_consumer.h"
#include "pool/iq_convert.h"
#include <fstream>
#include <iostream>
#include <cassert>
#include <random>
#include <chrono>
#include <cstdlib>
#include <new>
#include <time.h>
using namespace sdr;
namespace {
bool probe=false;size_t allocations=0,bytesAllocated=0;volatile float sink=0;
uint64_t cpu(){timespec t{};clock_gettime(CLOCK_THREAD_CPUTIME_ID,&t);return uint64_t(t.tv_sec)*1000000000+t.tv_nsec;}
template<class T> void save(std::ostream& o,const T& x){o.write(reinterpret_cast<const char*>(&x),sizeof x);}
std::vector<cf32> samples(int rate,size_t count){
 std::vector<cf32> v(count);double phase=0;
 for(size_t n=0;n<count;++n){double t=double(n)/rate;
  double m=.2*std::sin(2*PI*1100*t)+.1*std::cos(2*PI*19000*t)+.45*std::cos(2*PI*38000*t)*std::sin(2*PI*14500*t)+.03*std::cos(2*PI*57000*t);
  phase+=2*PI*(100000+75000*m)/rate;v[n]={float(.8*std::cos(phase)),float(.8*std::sin(phase))};
 }return v;
}
void deterministic(const char* path){
 std::ofstream out(path,std::ios::binary);
 for(int rate:{1024000,2048000,2000000,5120000}){
  auto v=samples(rate,131071);WfmDemodulator p(rate);p.tune(100000);
  for(int pass=0;pass<2;++pass){p.reset();p.resetMixerPhase();p.tune(100000);
   for(size_t n=0;n<v.size();++n){
    if(n==37000)p.tune(115000);
    if(n==74000)p.tune(-100000);
    if(n==100000){p.discontinuity();p.tune(0);}
    float pcm=0,mpx=0;bool has=false;bool ready=p.push(v[n],pcm,mpx,has);
    save(out,has);save(out,ready);if(has){save(out,n);save(out,mpx);}if(ready)save(out,pcm);
   }
  }
 }
 assert(out.good());std::cout<<"PASS WFM deterministic RF stereo/pilot/RDS-tone, snap/slew, reset, offset, MPX/PCM schedule\n";
}
void stream(int argc,char** argv){
 assert(argc==7);int rate=std::stoi(argv[4]),width=std::stoi(argv[5]),stride=std::stoi(argv[6]);
 assert(width>0&&width<=16384&&(stride==2||stride==4));
 std::ifstream in(argv[2],std::ios::binary);std::ofstream out(argv[3],std::ios::binary);assert(in&&out);
 WfmDemodulator direct(rate);VfoConsumer vfo(100000000,0,{VfoMode::Wfm,0,200000,false,-120},2);
 std::vector<uint8_t> raw(width*stride);std::vector<cf32> iq(width);uint64_t total=0,mpxCount=0,pcmCount=0;
 VfoPcmBlock pcm;VfoMpxBlock mpx;
 for(;;){in.read(reinterpret_cast<char*>(raw.data()),raw.size());auto size=in.gcount();if(!size)break;assert(size%stride==0);
  auto count=uint32_t(size/stride);auto converted=stride==4?convertCs16(raw.data(),size,count,iq.data(),iq.size()):convertCu8(raw.data(),size,count,iq.data(),iq.size());assert(converted.valid);
  std::vector<float> a,b;a.reserve(4096);b.reserve(4096);
  for(size_t n=0;n<count;++n){float x=0,y=0;bool h=false;if(direct.push(iq[n],x,y,h))a.push_back(x);if(h)b.push_back(y);}
  BlockMeta meta{{total, uint32_t(rate),100000000,0,false},count,stride==4?IqFormat::CS16_LE:IqFormat::CU8};vfo.process(iq.data(),meta);
  bool pa=vfo.read(0,1,pcm),pb=vfo.readMpx(0,1,mpx);
  assert(a.size()==(pa?pcm.count:0)&&b.size()==(pb?mpx.count:0));
  if(pa){assert(pcm.firstPcm==pcmCount&&pcm.sourceAnchor==0&&pcm.sourceRate==uint32_t(rate));assert(std::equal(a.begin(),a.end(),pcm.raw.begin()));pcmCount+=pcm.count;}
  if(pb){assert(mpx.first==mpxCount);assert(std::equal(b.begin(),b.end(),mpx.samples.begin()));mpxCount+=mpx.count;out.write(reinterpret_cast<char*>(mpx.samples.data()),mpx.count*4);}
  total+=count;
 }
 uint64_t expected=(total*256000+(rate==2000000?240000:0))/rate;
 assert(mpxCount==expected&&pcmCount==mpxCount/4&&!vfo.mpxDrops()&&!vfo.stats().outputDroppedBlocks);
 std::cout<<"PASS stream rate="<<rate<<" width="<<width<<" stride="<<stride<<" input="<<total<<" MPX="<<mpxCount<<" PCM="<<pcmCount<<" EOF-without-padding\n";
}
void lifecycle(){
 for(uint32_t rate:{1024000,2048000,2000000,5120000}){
  auto v=samples(rate,4032);VfoConsumer p(100000000,7,{VfoMode::Wfm,0,200000,false,-120},2);VfoMpxBlock m;VfoPcmBlock a;
  uint64_t origin=(1ULL<<43)+17;BlockMeta meta{{origin,rate,100000000,7,false},4032,IqFormat::CS16_LE};
  p.process(v.data(),meta);assert(p.read(7,1,a)&&p.readMpx(7,1,m));assert(a.sourceAnchor==origin&&a.firstPcm==0&&m.first==0);
  auto epoch=p.epoch();p.gap({7,7,SampleRange{origin+4032,origin+4155},0,123,{},false});assert(p.epoch()!=epoch);
  meta.first=origin+4155;p.reconfigure(meta);p.process(v.data(),meta);assert(p.read(7,1,a)&&p.readMpx(7,1,m));assert(a.sourceAnchor==meta.first&&a.firstPcm==0&&m.first==0);
  p.gap({7,7,{},0,{},{},true});meta.first+=4032;p.reconfigure(meta);p.process(v.data(),meta);assert(p.read(7,1,a)&&p.readMpx(7,1,m));assert(a.firstPcm==0&&m.first==0&&m.boundary.unlocatedGapCount==1);
  p.process(v.data(),meta);auto revision=p.configure(8,{VfoMode::Wfm,100000,200000,false,-120});assert(revision>1);assert(!p.read(8,revision,a)&&!p.readMpx(8,revision,m));
  meta.generation=8;meta.first+=4032;p.reconfigure(meta);p.process(v.data(),meta);assert(p.read(8,revision,a)&&p.readMpx(8,revision,m));assert(m.first==0);
 }
 std::cout<<"PASS WFM source clocks, known/unknown gaps, epoch reset, retune generation rejects queued PCM/MPX (cancellation gate)\n";
}
void benchmark(){
 std::cout<<"rate,construction_cpu_ns,allocated_bytes,cpu_per_input_s,worst_16384_cpu_ns,steady_allocations\n";
 for(int rate:{1024000,2048000,2000000,5120000}){
  bytesAllocated=0;probe=true;auto start=cpu();auto p=std::make_unique<WfmDemodulator>(rate);auto cost=cpu()-start;probe=false;auto memory=bytesAllocated;auto v=samples(rate,16384);p->tune(100000);
  for(auto x:v){float a,b;bool h;if(p->push(x,a,b,h))sink=a;}
  allocations=0;probe=true;start=cpu();uint64_t worst=0;
  for(int block=0;block<32;++block){auto tick=cpu();for(auto x:v){float a,b;bool h;if(p->push(x,a,b,h))sink=a;}worst=std::max(worst,cpu()-tick);}
  auto elapsed=cpu()-start;probe=false;assert(!allocations);
  std::cout<<rate<<','<<cost<<','<<memory<<','<<elapsed/1e9/(32.*v.size()/rate)<<','<<worst<<','<<allocations<<'\n';
 }
}
}
void* operator new(size_t n){if(probe){++allocations;bytesAllocated+=n;}if(auto p=std::malloc(n))return p;throw std::bad_alloc();}
void* operator new[](size_t n){return ::operator new(n);}void operator delete(void* p)noexcept{std::free(p);}void operator delete[](void* p)noexcept{std::free(p);}void operator delete(void* p,size_t)noexcept{std::free(p);}void operator delete[](void* p,size_t)noexcept{std::free(p);}
int main(int argc,char** argv){assert(argc>=2);std::string mode=argv[1];if(mode=="--dump"){assert(argc==3);deterministic(argv[2]);lifecycle();}else if(mode=="--stream")stream(argc,argv);else if(mode=="--benchmark")benchmark();else return 2;}
