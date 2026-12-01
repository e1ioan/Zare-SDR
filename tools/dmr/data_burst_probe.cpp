// SPDX-License-Identifier: GPL-3.0-or-later
// HOST DIAGNOSTIC ONLY: recovered burst bits may include private payloads.
// Keep output outside published source; not a message/position acceptance API.
#include "dmr_iq.h"
#include <fstream>
#include <iostream>
#include <iomanip>
int main(int argc,char**argv) {
 if(argc!=6){std::cerr<<"dmr_data_burst_probe CU8 RATE CENTER CHANNEL OUTPUT.csv\n";return 2;}
 zare::DmrIqSource src{"sms","sms",std::stoi(argv[2]),std::stoll(argv[3]),std::stoll(argv[4]),{}};
 zare::DmrIqFrontend f(src);f.reset(0); zare::DmrEngine e;
 std::ifstream in(argv[1],std::ios::binary);std::ofstream out(argv[5]);if(!in || !out)return 3;
 std::array<uint8_t,32768>b{};uint64_t first=0;unsigned gen=0;
 while(in.read((char*)b.data(),b.size())||in.gcount()) {
  auto p=f.process(b.data(),in.gcount(),first);first+=in.gcount()/2;
  for(size_t n=0;n<p.count;++n) {
   e.push(&p.pcm[n],1,p.first+n);const auto& d=e.protocol().dataBurst();
   if(d.generation==gen)continue;gen=d.generation;
   auto q=f.position(p.first+n);std::array<uint8_t,12> payload{};bool ok=zare::dmrDataPayload(d.bits,payload);
   out<<std::dec<<q.sample<<','<<q.third<<','<<d.slot<<','<<d.inputKind<<','<<d.color<<','<<d.type<<','<<ok<<',';
   if(ok)for(auto v:payload)out<<std::hex<<std::setw(2)<<std::setfill('0')<<int(v);
   out<<',';for(auto v:d.bits)out<<int(v);out<<'\n';
  }e.drain();
 }
}
