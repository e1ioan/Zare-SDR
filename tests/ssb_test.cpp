#include "../app/src/main/cpp/fm_receiver.h"
#include <cassert>
#include <iostream>
std::vector<uint8_t> tone(int rate,int side,double offset=0) {
 std::vector<uint8_t> iq(rate*2);
 for(int i=0;i<rate;++i) {double p=2*sdr::PI*(offset+side*1000)*i/rate;iq[i*2]=uint8_t(std::round(127.5+60*cos(p)));iq[i*2+1]=uint8_t(std::round(127.5+60*sin(p)));}return iq;
}
double amp(const std::vector<float>& a) {double re=0,im=0;for(size_t i=a.size()/2;i<a.size();++i) {assert(std::isfinite(a[i]));re+=a[i]*cos(2*sdr::PI*1000*i/64000);im+=a[i]*sin(2*sdr::PI*1000*i/64000);}return 4*hypot(re,im)/a.size();}
std::vector<float> decode(const std::vector<uint8_t>& iq,int rate,int side,int bw,int chunk,int offset=0,bool agc=false) {
 sdr::AmDemodulator d(rate,bw,side);d.setAgc(agc);d.tune(offset);std::vector<float> all,p;
 for(size_t i=0;i<iq.size();i+=chunk) {d.process(iq.data()+i,std::min<size_t>(chunk,iq.size()-i),p);all.insert(all.end(),p.begin(),p.end());}return all;
}
int main() {
 for(int rate:{1024000,2048000}) for(int side:{-1,1}) for(int bw:{2400,2800,3200}) {
  auto iq=tone(rate,side);auto a=decode(iq,rate,side,bw,32768),b=decode(iq,rate,side,bw,274);assert(a==b && a.size()==64000);
  assert(amp(a)>0.85 && amp(a)<1.0);
  auto wrong=decode(tone(rate,-side),rate,side,bw,32768);assert(amp(wrong)<0.005);
  auto shifted=decode(tone(rate,side,200000),rate,side,bw,32768,200000);assert(std::abs(amp(shifted)-amp(a))<0.02);
  auto autoGain=decode(iq,rate,side,bw,32768,0,true);assert(amp(autoGain)>0.35 && amp(autoGain)<0.45);
  sdr::ReceiverDsp engine(rate);assert(engine.configure(side==1?3:4,bw,-120));engine.process(iq.data(),iq.size(),b);assert(amp(b)>0.35);
  std::cout<<rate<<" "<<side<<" "<<bw<<" PASS: tone, image rejection, fragments, offset, AGC, dispatch\n";
 }
}
