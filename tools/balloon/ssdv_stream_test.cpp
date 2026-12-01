// SPDX-License-Identifier: GPL-3.0-or-later
// Host simulation: save finalized snapshots successfully, then release per image.
#include "../../native/balloon/ssdv_assembler.h"
#include <fstream>
#include <cassert>
#include <iostream>
using namespace sdr::balloon;
using Packet = std::array<uint8_t,256>; // Wenet fixture transport
int main(int argc,char**argv) {
    assert(argc==3);std::ifstream in(argv[1],std::ios::binary);
    SsdvAssembler assembler({2,4096,8*1024*1024,4080,4080*4080});assembler.beginSession(1);
    Packet packet{};uint64_t sample=0;size_t saved=0,complete=0,partial=0;
    auto saveReady=[&](bool all) {
        for(auto info:assembler.images()) {
            if(!info.finalized && !all)continue;
            auto image=assembler.snapshot(info.callsign,info.imageId);assert(image.decoded);
            const auto name=std::string(argv[2])+"/stream-"+std::to_string(saved)+".jpg";
            std::ofstream out(name,std::ios::binary);
            out.write(reinterpret_cast<const char*>(image.jpeg.data()),image.jpeg.size());out.close();assert(out);
            complete+=image.info.state==State::Complete;partial+=image.info.state==State::Partial;
            assert(assembler.release(info.callsign,info.imageId));++saved;
        }
    };
    while(in.read(reinterpret_cast<char*>(packet.data()),256)) {
        assert(packet[0]==0x55); // SSDV's sync byte is part of the packet, not stripped.
        auto admitted=assembler.accept(packet.data(),256,{1,sample++,0,434000000});
        if(admitted==Admission::Limit) {saveReady(false);admitted=assembler.accept(packet.data(),256,{1,sample++,0,434000000});}
        assert(admitted==Admission::Accepted);saveReady(false);
    }
    assembler.finish();saveReady(true);
    assert(saved==3 && complete==2 && partial==1 && assembler.storedPacketBytes()==0);
    std::cout<<"PASS modem/pool packets -> SSDV: saved 2 complete + 1 partial; per-image release\n";
}
