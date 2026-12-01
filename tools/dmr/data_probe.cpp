// SPDX-License-Identifier: GPL-3.0-or-later
// Host-only data evidence. No decoder journal consumer, device or output audio.
#include "dmr_iq.h"
#include <fstream>
#include <iostream>
#include <iomanip>
static void quoted(std::ostream& o,const std::string& s) {
    o<<'"';for(unsigned char c:s) {
        if(c=='"' || c=='\\')o<<'\\'<<char(c);
        else if(c<32)o<<"\\u00"<<std::hex<<std::setw(2)<<std::setfill('0')<<int(c)<<std::dec;
        else o<<char(c);
    }o<<'"';
}
int main(int argc,char**argv) {
    if(argc<7 || argc>8){std::cerr<<"dmr_data_probe CU8 RATE CENTER CHANNEL OUTPUT.jsonl CHUNK [ORIGIN]\n";return 2;}
    const size_t chunk=std::stoul(argv[6]);if(!chunk || chunk>16384)return 2;
    const uint64_t origin=argc==8?std::stoull(argv[7]):0;
    zare::DmrIqEngine e;zare::DmrIqSource source{"data-probe","segment",std::stoi(argv[2]),std::stoll(argv[3]),std::stoll(argv[4]),{}};
    e.start(source,origin,1);
    std::ifstream in(argv[1],std::ios::binary);std::ofstream out(argv[5]);if(!in || !out)return 3;
    std::vector<uint8_t> b(chunk*2);uint64_t first=origin,voices=0,events=0;
    auto drain=[&] {
        voices+=e.drain(1).size();
        for(const auto& a:e.drainData(1)) {
            const auto& v=a.event;++events;
            out<<"{\"kind\":"<<int(v.kind)<<",\"format\":"<<int(v.format)<<",\"reason\":"<<int(v.reason)
               <<",\"source\":"<<v.source<<",\"destination\":"<<v.destination<<",\"slot\":";
            if(v.slotKnown)out<<v.slot;else out<<"null";
            out<<",\"color\":"<<v.color<<",\"channelHz\":"<<source.channelHz<<",\"validation\":"<<v.validation
               <<",\"protection\":"<<int(v.protection)<<",\"duplicate\":"<<(v.duplicate?"true":"false")
               <<",\"firstSample\":"<<a.firstPosition.sample<<",\"firstThird\":"<<a.firstPosition.third
               <<",\"lastSample\":"<<a.lastPosition.sample<<",\"lastThird\":"<<a.lastPosition.third<<",\"text\":";
            quoted(out,v.text);out<<"}\n";
        }
    };
    while(in.read(reinterpret_cast<char*>(b.data()),b.size()) || in.gcount()) {
        const auto n=in.gcount();if(n%2 || !e.push(b.data(),n,first,1))return 4;
        first+=n/2;drain();
    }
    e.finish(1);drain();if(in.bad() || !out)return 5;
    const auto s=e.dataStats();
    std::cout<<"{\"complexSamples\":"<<first-origin<<",\"events\":"<<events<<",\"voiceFrames\":"<<voices
        <<",\"headers\":"<<s.headers<<",\"fecFailures\":"<<s.fecFailures<<",\"headerCrcFailures\":"<<s.headerCrcFailures
        <<",\"packetCrcFailures\":"<<s.packetCrcFailures<<",\"malformed\":"<<s.malformed<<",\"sequenceFailures\":"<<s.sequenceFailures
        <<",\"incomplete\":"<<s.incomplete<<",\"timeouts\":"<<s.timeouts<<",\"packets\":"<<s.packets<<",\"messages\":"<<s.messages
        <<",\"unsupported\":"<<s.unsupported<<",\"duplicates\":"<<s.duplicates<<",\"outputDrops\":"<<s.outputDrops+e.stats().dataOutputDrops<<"}\n";
}
