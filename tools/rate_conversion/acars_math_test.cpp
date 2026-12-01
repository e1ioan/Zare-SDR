// SPDX-License-Identifier: GPL-3.0-or-later
#include "../../native/common/complex_rate_converter.h"
#include <cassert>
#include <complex>
#include <iostream>
using namespace sdr::rate_conversion;
int main(){
 using C=std::complex<double>;
 for(unsigned factor:{8,16,40}){
  BoxcarCascade<C,3,40> stream;stream.reset(factor);unsigned produced=0;
  for(unsigned n=0;n<10000;++n){C out;
   if(stream.push(n==0?C{1,-1}:C{},out,(n+1)%4096==0)){
    ++produced;unsigned terms=0;
    for(unsigned a=0;a<factor;++a)for(unsigned b=0;b<factor;++b)if(n>=a+b&&n-a-b<factor)++terms;
    double expected=double(terms)/(factor*factor*factor);
    assert(std::abs(out-C{expected,-expected})<1e-14);
   }
  }assert(produced==10000/factor);
  stream.reset(factor);C out;
  for(unsigned n=0;n<100000;++n)stream.push(C{1,-1},out,(n+1)%4096==0);
  assert(std::abs(out-C{1,-1})<1e-12);
 }
 LinearDownsampler<C> linear;linear.reset(125000,64000);uint64_t k=0;
 for(uint64_t n=0;n<1000000;++n){C out;if(linear.push(C{double(n),-double(n)},out)){
  ++k;const double exact=double(k*125)/64-1;assert(out==C(exact,-exact));
 }}assert(k==1000000*64/125);
 // The optimized two-lane representation must preserve EVERY Double value,
 // not just values after the intentional Float PCM boundary.
 using Pair = double __attribute__((vector_size(16)));
 for (unsigned factor : {8,16,40}) {
  BoxcarCascade<C,3,40> scalar;
  BoxcarCascade<Pair,3,40> lanes;
  scalar.reset(factor); lanes.reset(factor);
  auto spec=blackman(128000,64000,129,6500);
  spec.order=Order::NewestFirst;spec.sinc=Sinc::NormalizedCutoff;
  Plan<double> taps(spec);
  FixedConverter<C,double,129> scalarFir;
  FixedConverter<Pair,double,129> laneFir;
  scalarFir.reset(taps);laneFir.reset(taps);
  LinearDownsampler<C> scalarLinear;
  LinearDownsampler<Pair> laneLinear;
  scalarLinear.reset(125000,64000);laneLinear.reset(125000,64000);
  for (unsigned n=0;n<65536;++n) {
   const double r=double(int((n*73)%65536)-32768)/32768;
   const double i=n%13?double(int((n*157)%65536)-32768)/32768:1e-10;
   C a;Pair b{};
   bool ready=scalar.push(C{r,i},a,(n+1)%4096==0);
   assert(ready==lanes.push(Pair{r,i},b,(n+1)%4096==0));
   if(!ready)continue;
   assert(a.real()==b[0]&&a.imag()==b[1]);
   C c;Pair d{};
   ready=scalarFir.push(taps,a,c);
   assert(ready==laneFir.push(taps,b,d));
   if(!ready)continue;
   assert(c.real()==d[0]&&c.imag()==d[1]);
   ready=scalarLinear.push(c,a);
   assert(ready==laneLinear.push(d,b));
   if(ready)assert(a.real()==b[0]&&a.imag()==b[1]);
  }
 }
 unsigned rejected=0;
 BoxcarCascade<C,3,40> box;
 for(unsigned f:{0,41})try{box.reset(f);}catch(const std::invalid_argument&){++rejected;}
 for(auto pair:{std::pair<unsigned,unsigned>{0,1},{1,0},{1,2},{10000001,1}})try{linear.reset(pair.first,pair.second);}catch(const std::invalid_argument&){++rejected;}
 auto spec=blackman(128000,64000,131,6500);Plan<double> plan(spec);FixedConverter<C,double,129> fixed;
 try{fixed.reset(plan);}catch(const std::invalid_argument&){++rejected;}
 assert(rejected==7);
 C continued;assert(!linear.push(C{1000000,-1000000},continued));
 assert(linear.push(C{1000001,-1000001},continued));
 assert(continued==C(1000000.953125,-1000000.953125));
 std::cout<<"PASS independent triple-boxcar convolution/DC/rebase/count, exact rational interpolation ramp/count, malformed bounds; scalar/vector Double identity\n";
}
