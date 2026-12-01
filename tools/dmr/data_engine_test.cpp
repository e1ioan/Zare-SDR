// SPDX-License-Identifier: GPL-3.0-or-later
#include "dmr_engine.h"
#include <cassert>
#include <fstream>
#include <iostream>
#include <vector>
int main(int argc,char**argv) {
    assert(argc==4 || argc==5);
    const int format=argc==5?std::stoi(argv[4]):2;size_t chunk=std::stoul(argv[2]);assert(chunk>0 && chunk<=16384);
    std::ifstream f(argv[1],std::ios::binary);assert(f);
    std::vector<int16_t> pcm(chunk);zare::DmrEngine e;uint64_t first=0;size_t count=0;
    while(f.read((char*)pcm.data(),pcm.size()*2)||f.gcount()) {
        assert(f.gcount()%2==0);auto n=f.gcount()/2;e.push(pcm.data(),n,first);first+=n;
        assert(e.drain().empty());
        for(const auto& a:e.drainData()) {
            assert(a.kind==zare::DmrDataKind::Message && a.text=="DATA TEST 001" && a.validation==(format==2?15:3) && int(a.format)==format);
            assert(a.source==12345 && a.destination==54321 && a.color==3);
            assert(a.slotKnown==(std::string(argv[3])=="bs"));
            assert(a.firstSample<a.lastSample && a.lastSample<first);
            ++count;
        }
    }
    e.finish();assert(e.drainData().empty());
    std::cout<<"messages="<<count<<" headers="<<e.dataStats().headers<<" fecFailures="<<e.dataStats().fecFailures<<" incomplete="<<e.dataStats().incomplete<<"\n";
    assert(count==3);
}
