// Host-only test of the EXISTING native NFM decoder tap. No JNI or playback.
#include "nfm.h"
#include <fstream>
#include <iostream>
int main(int argc,char** argv) {
    if(argc!=4)return 2;
    sdr::NfmDemodulator nfm(std::stoi(argv[1]),12500);
    std::ifstream input(argv[2],std::ios::binary);std::ofstream output(argv[3],std::ios::binary);
    std::vector<uint8_t> block(32768);std::vector<float> pcm;
    while(input) {input.read(reinterpret_cast<char*>(block.data()),block.size());int n=input.gcount();
        if(n==0)break;nfm.process(block.data(),n,pcm);
        output.write(reinterpret_cast<char*>(pcm.data()),pcm.size()*sizeof(float));}
    return output?0:3;
}
