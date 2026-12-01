#include "app/src/main/cpp/fm_receiver.h"
#include <algorithm>
#include <cstdio>
#include <cstdlib>
#include <fstream>
#include <iostream>
#include <stdexcept>
#include <vector>
int main(int argc,char** argv) {
    if(argc!=4) {std::cerr<<"usage: native-iq-to-mpx input.cu8 output.f32 samplerate\n";return 2;}
    const int rate=std::atoi(argv[3]);
    std::ifstream in(argv[1],std::ios::binary);
    std::ofstream out(argv[2],std::ios::binary);
    if(!in || !out) {std::cerr<<"cannot open input/output\n";return 2;}
    sdr::ReceiverDsp dsp(rate);
    std::vector<uint8_t> iq(32768);
    std::vector<float> pcm,mpx;
    uint64_t mpxCount=0,pcmCount=0;
    while(in){
        in.read(reinterpret_cast<char*>(iq.data()),iq.size());
        auto n=in.gcount();
        if(!n) break;
        if(n%2) throw std::runtime_error("truncated IQ pair");
        dsp.process(iq.data(),n,pcm,&mpx);
        pcmCount+=pcm.size();mpxCount+=mpx.size();
        out.write(reinterpret_cast<const char*>(mpx.data()),mpx.size()*sizeof(float));
    }
    std::cout<<"native WFM MPX "<<mpxCount<<" PCM "<<pcmCount<<"\n";
}
