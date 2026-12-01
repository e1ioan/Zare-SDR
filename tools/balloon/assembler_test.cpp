// SPDX-License-Identifier: GPL-3.0-or-later
#include "../../native/balloon/ssdv_assembler.h"
#include "../../native/ssdv/vendor/ssdv.h"
#include <cassert>
#include <fstream>
#include <iostream>
#include <random>
#include <iterator>
#include <algorithm>
using namespace sdr::balloon;
using Packet = std::array<uint8_t,256>; // Wenet fixture transport
static Observation obs(uint64_t session=1) { return {session, 1234, 5678, 434000000}; }
static std::vector<Packet> read(const std::string& file) {
    std::ifstream stream(file, std::ios::binary); std::vector<Packet> packets; Packet p;
    while (stream.read(reinterpret_cast<char*>(p.data()), 256)) packets.push_back(p);
    assert(!packets.empty()); return packets;
}
static void save(const Snapshot& snapshot, const std::string& path) {
    assert(snapshot.decoded); assert(snapshot.jpeg.size() > 600);
    std::ofstream stream(path, std::ios::binary);
    stream.write(reinterpret_cast<const char*>(snapshot.jpeg.data()), snapshot.jpeg.size());
}
static Admission feed(SsdvAssembler& a, const Packet& p, uint64_t session=1) {
    return a.accept(p.data(), p.size(), obs(session));
}
static Snapshot snap(SsdvAssembler& a) {
    auto info=a.images().at(0); return a.snapshot(info.callsign, info.imageId);
}
static void crc(Packet& p) {
    uint32_t v=~0u;
    for (size_t i=1;i<252;i++) { v^=p[i]; for(int j=0;j<8;j++) v=(v>>1)^((v&1)?0xedb88320u:0u); }
    v=~v; for(int i=0;i<4;i++) p[252+i]=uint8_t(v>>(24-8*i));
}
int main(int argc,char** argv) {
    assert(argc==4); const auto normal=read(argv[1]), nofec=read(argv[2]);
    int checks=0;
    for(const auto* packets : {&normal,&nofec}) {
        assert(packets->size()>10);
        SsdvAssembler a; a.beginSession(1);
        for(auto& p:*packets) assert(feed(a,p)==Admission::Accepted);
        assert(snap(a).info.state==State::Complete);
        const auto clean=snap(a).jpeg;
        save(snap(a),std::string(argv[3])+(packets==&normal?"/normal.jpg":"/nofec.jpg")); ++checks;
        assert(feed(a,packets->front())==Admission::Duplicate);
        assert(a.counters().duplicates==1); ++checks;
        auto reversed=*packets; std::reverse(reversed.begin(),reversed.end());
        SsdvAssembler b; b.beginSession(1);
        for(auto& p:reversed) assert(feed(b,p)==Admission::Accepted);
        assert(snap(b).jpeg==clean && snap(b).info.state==State::Complete); ++checks;
        SsdvAssembler loss; loss.beginSession(1);
        for(size_t i=0;i<packets->size();i++) if(i!=2) assert(feed(loss,(*packets)[i])==Admission::Accepted);
        assert(snap(loss).info.state!=State::Complete && snap(loss).info.observedGaps==1);
        assert(snap(loss).info.totalPackets==packets->size());
        save(snap(loss),std::string(argv[3])+(packets==&normal?"/loss-rs.jpg":"/loss-no.jpg")); ++checks;
        assert(feed(loss,(*packets)[2])==Admission::Accepted);
        assert(snap(loss).jpeg==clean && snap(loss).info.state==State::Complete); ++checks;
        SsdvAssembler partial; partial.beginSession(1);
        for(size_t i=0;i+1<packets->size();i++) feed(partial,(*packets)[i]);
        assert(!snap(partial).info.totalPackets); partial.finish(); partial.finish();
        assert(snap(partial).info.state==State::Partial);
        assert(feed(partial,packets->back())==Admission::Stale);
        save(snap(partial),std::string(argv[3])+(packets==&normal?"/partial-rs.jpg":"/partial-no.jpg")); ++checks;
        SsdvAssembler onlyEnd; onlyEnd.beginSession(1); feed(onlyEnd,packets->back());
        assert(snap(onlyEnd).info.state!=State::Complete); ++checks;
        SsdvAssembler lateStart; lateStart.beginSession(1);
        for(size_t i=1;i<packets->size();i++) feed(lateStart,(*packets)[i]);
        assert(snap(lateStart).info.observedGaps==1);
        save(snap(lateStart),std::string(argv[3])+(packets==&normal?"/late-rs.jpg":"/late-no.jpg")); ++checks;
        SsdvAssembler tiny({4,4096,1024,2048,2048*2048}); tiny.beginSession(1);
        for(auto& p:*packets) feed(tiny,p);
        assert(!snap(tiny).decoded && snap(tiny).jpeg.empty()); ++checks;
    }
    SsdvAssembler a; a.beginSession(1);
    auto corrupt=normal[0]; for(int i=0;i<12;i++) corrupt[20+i]^=uint8_t(i+1);
    assert(feed(a,corrupt)==Admission::Accepted);
    assert(a.counters().correctedPackets==1 && a.counters().correctedSymbols==12); ++checks;
    corrupt=normal[1]; for(int i=0;i<40;i++) corrupt[20+i]^=uint8_t(i+1);
    assert(feed(a,corrupt)==Admission::Invalid); ++checks;
    corrupt=nofec[0]; corrupt[20]^=7; assert(feed(a,corrupt)==Admission::Invalid); ++checks;
    assert(a.accept(normal[0].data(),255,obs())==Admission::Invalid);
    assert(a.accept(nullptr,256,obs())==Admission::Invalid); ++checks;
    assert(feed(a,normal[1],2)==Admission::Stale); ++checks;
    a.expire(); assert(snap(a).info.state==State::Expired);
    assert(feed(a,normal[1])==Admission::Stale); a.beginSession(2);
    assert(a.images().empty() && a.storedPacketBytes()==0);
    assert(feed(a,nofec[0],2)==Admission::Accepted); ++checks;
    corrupt=nofec[0]; corrupt[20]^=1; crc(corrupt);
    assert(feed(a,corrupt,2)==Admission::Conflict); assert(!snap(a).decoded);
    assert(feed(a,nofec[1],2)==Admission::Conflict); ++checks;
    a.beginSession(3); assert(feed(a,nofec[0],3)==Admission::Accepted);
    corrupt=nofec[1]; corrupt[9]--; crc(corrupt);
    assert(feed(a,corrupt,3)==Admission::Conflict); ++checks;
    a.beginSession(4); corrupt=nofec[0]; corrupt[9]=0; crc(corrupt);
    assert(feed(a,corrupt,4)==Admission::Invalid); ++checks;
    corrupt=nofec[0]; corrupt[9]=255; crc(corrupt);
    assert(feed(a,corrupt,4)==Admission::Accepted); ++checks;
    SsdvAssembler bound({1,2,8*1024*1024,2048,2048*2048}); bound.beginSession(1);
    feed(bound,nofec[0]); feed(bound,nofec[1]);
    assert(feed(bound,nofec[2])==Admission::Limit && bound.storedPacketBytes()==512);
    corrupt=nofec[0]; corrupt[6]++; crc(corrupt);
    assert(feed(bound,corrupt)==Admission::Limit); ++checks;
    a.beginSession(5); corrupt=nofec[0]; corrupt[2]=0xff; crc(corrupt);
    assert(feed(a,corrupt,5)==Admission::Accepted); snap(a); ++checks;
    a.beginSession(6); corrupt=nofec[0]; corrupt[12]=255; crc(corrupt);
    assert(feed(a,corrupt,6)==Admission::Invalid); ++checks;
    a.beginSession(7); corrupt=nofec[0]; corrupt[7]=255; corrupt[8]=255; crc(corrupt);
    assert(feed(a,corrupt,7)==Admission::Limit); ++checks;
    // Reused image ID in a new explicit namespace cannot receive late old packets.
    a.beginSession(8); feed(a,nofec[0],8); a.beginSession(9);
    assert(feed(a,nofec[1],8)==Admission::Stale && a.images().empty()); ++checks;
    // Save/release reclaims capacity, and same wire ID can be reused in-session.
    SsdvAssembler flight({1,4096,8*1024*1024,4080,4080*4080}); flight.beginSession(1);
    feed(flight,nofec[0]); auto first=flight.images().front();
    save(snap(flight),std::string(argv[3])+"/released.jpg");
    assert(flight.release(first.callsign,7) && !flight.release(first.callsign,7));
    assert(flight.storedPacketBytes()==0);
    corrupt=nofec[0]; corrupt[20]^=1; crc(corrupt);
    assert(feed(flight,corrupt)==Admission::Accepted); ++checks;
    assert(flight.release(first.callsign,7));
    // A full budget finalizes the old image before returning Limit: save/release/retry.
    for(int id=250;id<550;id++) {
        corrupt=nofec[0]; corrupt[6]=uint8_t(id); crc(corrupt);
        auto admission=feed(flight,corrupt);
        if (admission==Admission::Limit) {
            const auto old=flight.images().front();
            assert(old.finalized && old.state==State::Partial);
            auto image=flight.snapshot(old.callsign,old.imageId); assert(image.decoded);
            assert(flight.release(old.callsign,old.imageId));
            admission=feed(flight,corrupt);
        }
        assert(admission==Admission::Accepted && flight.images().size()==1);
    } ++checks;
    SsdvAssembler supersede; supersede.beginSession(1);
    for(auto& p:nofec) feed(supersede,p);
    corrupt=nofec[0]; corrupt[6]=8; crc(corrupt); feed(supersede,corrupt);
    auto old=supersede.snapshot(first.callsign,7);
    assert(old.info.finalized && old.info.state==State::Complete);
    assert(feed(supersede,nofec[0])==Admission::Stale);
    assert(!supersede.snapshot(first.callsign,8).info.finalized); ++checks;
    corrupt=nofec[0]; corrupt[6]=6; crc(corrupt); feed(supersede,corrupt);
    assert(!supersede.snapshot(first.callsign,8).info.finalized); ++checks;
    corrupt=nofec[0]; corrupt[2]^=1; corrupt[6]=9; crc(corrupt); feed(supersede,corrupt);
    assert(!supersede.snapshot(first.callsign,8).info.finalized); ++checks;
    SsdvAssembler reusable; reusable.beginSession(1); feed(reusable,nofec[0]);
    auto preview=snap(reusable); const size_t scratch=reusable.scratchCapacity();
    assert(scratch<8*1024*1024 && snap(reusable).jpeg==preview.jpeg && reusable.scratchCapacity()==scratch); ++checks;
    auto maximum=read(std::string(argv[3])+"/max.bin");
    SsdvAssembler large; large.beginSession(1);
    for(auto& p:maximum) assert(feed(large,p)==Admission::Accepted);
    assert(snap(large).info.state==State::Complete && snap(large).info.width==4080 && snap(large).info.height==4080);
    save(snap(large),std::string(argv[3])+"/max.jpg"); ++checks;
    // Seeded invalid transport input stress; no valid packet should be invented.
    a.beginSession(5); std::mt19937 rng(17011);
    for(int n=0;n<10000;n++) { for(auto& v:corrupt) v=uint8_t(rng()); assert(feed(a,corrupt,5)==Admission::Invalid); }
    assert(a.storedPacketBytes()==0); ++checks;
    // Integrity-valid garbage exercises JPEG parser without trusting the payload.
    for(int n=0;n<1000;n++) {
        a.beginSession(6+n); corrupt=nofec[0];
        for(int i=15;i<252;i++) corrupt[i]=uint8_t(rng());
        crc(corrupt);
        assert(feed(a,corrupt,6+n)==Admission::Accepted); snap(a);
    } ++checks;
    std::cout << "PASS " << checks << " checks; 10000 invalid and 1000 CRC-valid fuzz packets\n";
}
