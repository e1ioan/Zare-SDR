#include "app/src/main/cpp/wfm.h"
#include <cassert>
#include <vector>
#include <iostream>
#include <cmath>
int main(){
 for(int rate: {1024000,2048000}) {
  std::vector<uint8_t> iq(10000);for(size_t i=0;i<iq.size();i++)iq[i]=(i*41+17)&255;
  sdr::WfmDemodulator full(rate),parts(rate);
  std::vector<float> fullAudio,fullMpx,pcm,mpx,chunk;
  full.process(iq.data(),iq.size(),fullAudio,&fullMpx);
  const int fragmentSizes[]={14,26,68,100,86,22,2,1006,74,862};
  int pos=0,step=0;
  while(pos<int(iq.size())) {
   int n=std::min(fragmentSizes[step++%10],int(iq.size())-pos);
   parts.process(iq.data()+pos,n,pcm,&mpx);
   chunk.insert(chunk.end(),mpx.begin(),mpx.end());
   pos+=n;
  }
  assert(fullMpx.size()==chunk.size());
  for(size_t k=0;k<chunk.size();k++)assert(std::abs(fullMpx[k]-chunk[k])<1e-6);
  assert(fullMpx.size()==(iq.size()/2)/(rate/256000));
  std::cout<<"PASS native explicit WFM MPX count rate="<<rate
      <<" mpx="<<fullMpx.size()<<" PCM="<<fullAudio.size()<<"\n";
 }
}
