#include "../../native/balloon/ssdv_assembler.h"
#include <fstream>
#include <cassert>
#include <iostream>
using namespace sdr::balloon;
int main(int argc,char** argv) {
 assert(argc==4);size_t length=std::stoul(argv[1]);SsdvAssembler a({},length);a.beginSession(1);
 std::ifstream in(argv[2],std::ios::binary);std::vector<uint8_t> packet(length);size_t count=0;
 while(in.read(reinterpret_cast<char*>(packet.data()),length)) {
  assert(a.accept(packet.data(),length,{1,count,0,0})==Admission::Accepted);
  const auto info=a.lastAccepted();assert(info && info->highestMcu<info->totalMcus);
  assert(a.accept(packet.data(),length,{1,count,0,0})==Admission::Duplicate);
  ++count;assert(a.storedPacketBytes()==count*length);
 }
 auto i=a.images().at(0);auto snap=a.snapshot(i.callsign,i.imageId);assert(snap.decoded && snap.info.state==State::Complete);
 std::ofstream out(argv[3],std::ios::binary);out.write(reinterpret_cast<char*>(snap.jpeg.data()),snap.jpeg.size());
 for(auto n:{0,19,51,257}) {bool rejected=false;try{SsdvAssembler invalid({},n);}catch(const std::invalid_argument&){rejected=true;}assert(rejected);}
 assert(a.accept(packet.data(),length-1,{1,999,0,0})==Admission::Invalid);
 assert(a.release(i.callsign,i.imageId));assert(a.storedPacketBytes()==0);
 assert(a.accept(packet.data(),length,{1,1000,0,0})==Admission::Accepted);
 std::cout<<"PASS variable packet length "<<length<<" count="<<count<<"; progress, duplicates, memory accounting, invalid lengths, release/reuse\n";
}
