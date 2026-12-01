// SPDX-License-Identifier: GPL-3.0-or-later
// Host diagnostic: 48k S16 discriminator to private recovered burst bytes.
// No partial packet is promoted to a message. Output is not a production API.
#include "dmr_engine.h"
#include <fstream>
#include <iostream>
#include <iomanip>
int main(int argc,char**argv) {
    if(argc!=3){std::cerr<<"dmr_data_dis_burst_probe INPUT.s16 PRIVATE_OUTPUT.csv\n";return 2;}
    std::ifstream in(argv[1],std::ios::binary);std::ofstream out(argv[2]);
    if(!in || !out)return 3;
    zare::DmrEngine e;uint64_t n=0;unsigned gen=0,events=0;int16_t v;
    while(in.read(reinterpret_cast<char*>(&v),2)) {
        e.push(&v,1,n++);const auto& d=e.protocol().dataBurst();
        if(d.generation!=gen) {
            gen=d.generation;std::array<uint8_t,12> p{};bool ok=zare::dmrDataPayload(d.bits,p);
            out<<std::dec<<n<<','<<d.slot<<','<<d.inputKind<<','<<d.color<<','<<d.type<<','<<ok<<',';
            if(ok)for(auto b:p)out<<std::hex<<std::setw(2)<<std::setfill('0')<<int(b);
            out<<'\n';
        }
        e.drain();events+=e.drainData().size();
    }
    if(in.gcount()!=0 || in.bad())return 4;
    e.finish();events+=e.drainData().size();const auto& s=e.dataStats();
    std::cout<<"{\"events\":"<<events<<",\"headers\":"<<s.headers
        <<",\"fecFailures\":"<<s.fecFailures<<",\"headerCrcFailures\":"<<s.headerCrcFailures
        <<",\"packetCrcFailures\":"<<s.packetCrcFailures<<",\"incomplete\":"<<s.incomplete
        <<",\"packets\":"<<s.packets<<",\"messages\":"<<s.messages
        <<",\"unsupported\":"<<s.unsupported<<"}\n";
    return out?0:5;
}
