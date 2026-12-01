// SPDX-License-Identifier: GPL-3.0-or-later
#include "preview.h"
#include <vector>
#include <cassert>
#include <iostream>
using namespace zare::rsp;
std::vector<uint8_t> signal(int samples,bool fm,double hz=0){std::vector<uint8_t>b(samples*4);double phase=0;
 for(int n=0;n<samples;++n){phase+=2*pi*(fm?30000*std::sin(2*pi*1000*n/2000000.):hz)/2000000;
  for(int k=0;k<2;++k){int v=int(16000*(k?std::sin(phase):std::cos(phase)));uint16_t u=uint16_t(v);b[n*4+k*2]=uint8_t(u);b[n*4+k*2+1]=uint8_t(u>>8);}}
 return b;}
std::vector<float> decode(Preview& d,const std::vector<uint8_t>& b,int chunk){std::vector<float>out;float pcm[101];for(size_t i=0;i<b.size();i+=chunk){int n=d.process(b.data()+i,int(std::min(size_t(chunk),b.size()-i)),pcm,101);out.insert(out.end(),pcm,pcm+n);}return out;}
int main(){auto b=signal(400000,true);Preview a,c;auto x=decode(a,b,16128),y=decode(c,b,12);assert(x.size()==10000&&x==y);
 double re=0,im=0,power=0;for(size_t n=1000;n<x.size();++n){re+=x[n]*std::cos(2*pi*1000*n/50000);im+=x[n]*std::sin(2*pi*1000*n/50000);power+=x[n]*x[n];}
 double amp=2*std::hypot(re,im)/(x.size()-1000);assert(amp>.13&&amp<.17);assert(amp*amp*(x.size()-1000)/2/power>.98);
 a.reset();assert(decode(a,b,16128)==x); // gap reset independent of old phase/filter state
 auto tone=signal(200000,false,125000);Preview spec;decode(spec,tone,16128);int peak=int(std::max_element(spec.spectrum.begin(),spec.spectrum.end())-spec.spectrum.begin());assert(peak==576);assert(spec.spectrum[peak]>-7&&spec.spectrum[peak]<-5);
 // Independently evaluate actual FIR response: passband and rejection beyond new Nyquist.
 Decimator<161,8,std::complex<float>> f(100000./2000000);
 auto response=[&](double hz){std::complex<double>v{};for(size_t i=0;i<f.taps.size();++i)v+=double(f.taps[i])*std::polar(1.,-2*pi*hz*i/2000000);return std::abs(v);};
 assert(response(75000)>.98);assert(response(150000)<.004);assert(response(500000)<.002);
 Decimator<129,5,float> af(15000./250000);std::complex<double>v{};for(size_t i=0;i<af.taps.size();++i)v+=double(af.taps[i])*std::polar(1.,-2*pi*25000*i/250000);assert(std::abs(v)<.003);
 float pcm[101];bool rejected=false;try{a.process(b.data(),3,pcm,101);}catch(const std::invalid_argument&){rejected=true;}assert(rejected);
 std::cout<<"PASS CS16 preview: analytic FM amplitude/tone purity, arbitrary chunks/exact 50k counts, reset, FFT sign/frequency/scaling, FIR alias rejection, bounds\n";
}
