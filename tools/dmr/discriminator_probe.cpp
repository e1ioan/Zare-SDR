// SPDX-License-Identifier: GPL-3.0-or-later
// Test-only production IQ frontend dump; no device or decoder instance.
#include "dmr_iq.h"
#include <fstream>
#include <iostream>
int main(int argc,char**argv) {
    if(argc!=6) {std::cerr<<"discriminator_probe CU8 RATE CENTER CHANNEL OUTPUT.s16\n";return 2;}
    zare::DmrIqSource source{"comparison","comparison",std::stoi(argv[2]),std::stoll(argv[3]),std::stoll(argv[4]),{}};
    zare::DmrIqFrontend frontend(source);frontend.reset(0);
    std::ifstream in(argv[1],std::ios::binary);std::ofstream out(argv[5],std::ios::binary);
    if(!in || !out)return 3;
    std::array<uint8_t,32768> bytes{};uint64_t first=0,count=0,firstOrdinal=0;
    while(in.read(reinterpret_cast<char*>(bytes.data()),bytes.size()) || in.gcount()) {
        auto n=in.gcount();if(n%2)return 4;
        auto block=frontend.process(bytes.data(),n,first);first+=n/2;
        if(!count && block.count)firstOrdinal=block.first;
        for(size_t i=0;i<block.count;++i) {
            uint16_t v=uint16_t(block.pcm[i]);out.put(char(v&255));out.put(char(v>>8));
        }
        count+=block.count;
    }
    out.flush();if(in.bad() || !out)return 5;
    std::cout<<"{\"complexSamples\":"<<first<<",\"first48kOrdinal\":"<<firstOrdinal<<",\"samples\":"<<count<<"}\n";
}
