// SPDX-License-Identifier: GPL-3.0-or-later
// Test-only external MMDVMHost FEC encoder; never an Android dependency.
#include "dmr_data.h"
#include "BPTC19696.h"
#include "DMRSlotType.h"
#include "DMRDefines.h"
#include <cassert>
#include <fstream>
#include <iostream>
#include <vector>
#include <cstring>
using namespace zare;
using Packet=std::vector<uint8_t>;
Packet read(const std::string& p){std::ifstream f(p,std::ios::binary);assert(f);return Packet(std::istreambuf_iterator<char>(f),{});}
void air(const uint8_t* p,uint8_t (&bits)[196]) {
    unsigned char b[33]{};CBPTC19696 fec;fec.encode(p,b);
    for(int i=0;i<196;++i){const int j=i<98?i:i+68;bits[i]=(b[j/8]>>(7-j%8))&1;}
}
void block(DmrDataDecoder& d,const Packet& p,size_t index,uint64_t at,int slot=0,int kind=0,int color=3,int flip=-1) {
    uint8_t b[196];air(p.data()+12*index,b);if(flip>=0)b[flip]^=1;
    d.accept(b,index?7:6,slot,color,kind,at);
}
void feed(DmrDataDecoder& d,const Packet& p,uint64_t first=100,int slot=0,int kind=0) {
    for(size_t i=0;i<p.size()/12;++i)block(d,p,i,first+i*2880,slot,kind);
}
// Actual 48 kHz discriminator generated with MMDVM slot/FEC encoders. Includes
// mobile gaps or independently encoded repeater slot 2 idle; no received RF.
void waveform(const Packet& p,const std::string& file,bool mobile) {
    std::ofstream f(file,std::ios::binary);
    auto sample=[&](int16_t v){f.put(char(v));f.put(char(uint16_t(v)>>8));};
    auto sym=[&](int v){int16_t level[]={6000,18000,-6000,-18000};for(int i=0;i<10;++i)sample(level[v]);};
    for(int i=0;i<480;++i)sym(i%2?1:3);
    for(int repeat=0;repeat<3;++repeat) {
        for(size_t index=0;index<p.size()/12;++index)for(int slot=0;slot<2;++slot) {
            if(mobile && slot==1){for(int j=0;j<1440;++j)sample(0);continue;}
            unsigned char b[33]{};CBPTC19696 fec;unsigned char zero[12]{};
            fec.encode(slot?zero:p.data()+index*12,b);
            for(int j=0;j<7;++j)b[13+j]|=(mobile?MS_SOURCED_DATA_SYNC:BS_SOURCED_DATA_SYNC)[j];
            CDMRSlotType type;type.setColorCode(3);type.setDataType(slot?9:(index?7:6));type.getData(b);
            if(mobile)for(int j=0;j<120;++j)sample(0);
            else {
                const int map[]={0,7,8,9,1,10,11,12,2,13,14,15,3,16,4,17,18,19,5,20,21,22,6,23};
                int c[24]={1,slot,0,0};c[4]=c[0]^c[1]^c[2];c[5]=c[1]^c[2]^c[3];c[6]=c[0]^c[1]^c[3];
                for(int j=0;j<24;j+=2)sym(c[map[j]]*2+c[map[j+1]]);
            }
            for(int j=0;j<264;j+=2)sym((b[j/8]>>(6-j%8))&3);
        }
        for(int j=0;j<24000;++j)sample(0);
    }
}
int main(int argc,char**argv) {
    assert(argc==2);const std::string path=argv[1];auto valid=read(path+"/valid.bin");
    assert(valid.size()%12==0);const size_t count=valid.size()/12;
    DmrDataDecoder d;feed(d,valid);auto out=d.drain();assert(out.size()==1);
    assert(out[0].kind==DmrDataKind::Message && out[0].text=="DATA TEST 001" && out[0].validation==15);
    assert(out[0].source==12345 && out[0].destination==54321 && out[0].group && out[0].slot==1 && out[0].slotKnown);
    assert(out[0].firstSample==100 && out[0].lastSample==100+(count-1)*2880 && !out[0].duplicate);
    feed(d,valid,22000);assert(d.drain().at(0).duplicate);d.reset();feed(d,valid);assert(!d.drain().at(0).duplicate);
    for(auto mode:{"unicode","long"}) {
        d.reset();feed(d,read(path+"/"+mode+".bin"));auto x=d.drain();assert(x.size()==1 && x[0].kind==DmrDataKind::Message);
        if(std::string(mode)=="unicode")assert(x[0].text==u8"Porto șț 📡");
        else {std::string expected;for(int i=0;i<12;++i)expected+="0123456789 ";assert(x[0].text==expected);}
    }
    for(auto mode:{"length-delimited","length-delimited-unicode","length-delimited-one"}) {
        auto p=read(path+"/"+mode+".bin");d.reset();feed(d,p);auto x=d.drain();
        assert(x.size()==1 && x[0].kind==DmrDataKind::Message && x[0].validation==15);
        const std::string expected=std::string(mode)=="length-delimited-one"?"A":
            std::string(mode)=="length-delimited-unicode"?u8"Porto șț 📡":"DATA TEST 001";
        assert(x[0].text==expected);
        // A missing last block never becomes text, including a known prefix.
        for(size_t stop=1;stop<p.size()/12;++stop) {
            d.reset();for(size_t i=0;i<stop;++i)block(d,p,i,100+i*2880);
            d.finish();assert(d.drain().empty());
        }
        p.back()^=1;d.reset();feed(d,p);assert(d.drain().empty());
    }
    for(auto mode:{"bad-packet-crc","bad-count","bad-header-crc"}) {
        d.reset();feed(d,read(path+"/"+mode+".bin"));assert(d.drain().empty());
    }
    for(auto mode:{"bad-unicode","bad-tms-length","unknown-tms","empty-text","interior-nul","double-nul","odd-text"}) {
        d.reset();feed(d,read(path+"/"+mode+".bin"));auto x=d.drain();assert(x.size()==1 && x[0].kind==DmrDataKind::Packet && x[0].text.rfind("Payload (hex): ",0)==0 && x[0].protection==DmrDataProtection::Unknown);
    }
    for(auto prefix:{"", "private-"}) {
        for(auto mode:{"bad-udp","bad-ip","wrong-id"}) {
            d.reset();feed(d,read(path+"/"+prefix+mode+".bin"));auto x=d.drain();
            assert(x.size()==1 && x[0].kind==DmrDataKind::Message && x[0].text=="DATA TEST 001" && (x[0].validation&3)==3);
            if(std::string(mode)=="bad-udp")assert(!(x[0].validation&8));
            if(std::string(mode)=="bad-ip")assert(!(x[0].validation&4));
        }
        d.reset();feed(d,read(path+"/"+prefix+"bad-padding.bin"));auto x=d.drain();
        assert(x.size()==1 && (x[0].validation&3)==3 && x[0].text.rfind("Payload (hex): ",0)==0);
    }
    d.reset();feed(d,read(path+"/zero-udp.bin"));assert(d.drain().at(0).validation==7);
    for(auto mode:{"confirmed","extended","fragmented","protected-udt"}) {
        d.reset();feed(d,read(path+"/"+mode+".bin"));auto x=d.drain();assert(x.size()==1 && x[0].kind==DmrDataKind::Unsupported && x[0].text.empty() && x[0].payload.empty() && x[0].validation==1);
        if(std::string(mode)=="protected-udt")assert(x[0].protection==DmrDataProtection::Protected);
    }
    // Accept exactly A0/E0 text, not ACK responses or other control/flag variants.
    for(int opcode=0;opcode<256;++opcode) {
        const char* hex="0123456789abcdef";
        std::string name="opcode-";name+=hex[opcode>>4];name+=hex[opcode&15];
        d.reset();feed(d,read(path+"/"+name+".bin"));auto x=d.drain();assert(x.size()==1);
        assert(!x[0].group && x[0].validation==15);
        if(opcode==0xa0 || opcode==0xe0)assert(x[0].kind==DmrDataKind::Message && x[0].text=="DATA TEST 001");
        else assert(x[0].kind==DmrDataKind::Packet && x[0].text.rfind("Payload (hex): ",0)==0 && x[0].protection==DmrDataProtection::Unknown);
    }
    for(auto mode:{"valid","length-delimited"}) {
        auto p=read(path+"/private-"+mode+".bin");d.reset();feed(d,p);auto x=d.drain();
        assert(x.size()==1 && x[0].text=="DATA TEST 001" && !x[0].group && x[0].validation==15);
        for(size_t stop=1;stop<p.size()/12;++stop) {
            d.reset();for(size_t i=0;i<stop;++i)block(d,p,i,100+i*2880);
            d.finish();d.finish();assert(d.drain().empty());
        }
    }
    for(auto mode:{"bad-packet-crc","bad-count","bad-header-crc"}) {
        d.reset();feed(d,read(path+"/private-"+mode+".bin"));assert(d.drain().empty());
    }
    for(auto mode:{"bad-unicode","bad-tms-length","unknown-tms","empty-text","interior-nul","double-nul","odd-text"}) {
        d.reset();feed(d,read(path+"/private-"+mode+".bin"));auto x=d.drain();
        assert(x.size()==1 && x[0].kind==DmrDataKind::Packet && x[0].text.rfind("Payload (hex): ",0)==0 && x[0].protection==DmrDataProtection::Unknown);
    }
    // Narrow D-SMS and experimental H-SMS profiles share the same bounded
    // assembly, CRC and original clocks. Fixtures are generated, never RF repairs.
    for(auto kind:{"dsms","hsms"}) {
        for(auto mode:{"valid","private","unicode","one"}) {
            auto p=read(path+"/"+kind+"-"+mode+".bin");d.reset();feed(d,p);auto x=d.drain();
            assert(x.size()==1 && x[0].kind==DmrDataKind::Message && x[0].validation==3);
            assert(x[0].protection==DmrDataProtection::Clear && x[0].group==(std::string(mode)!="private"));
            assert(x[0].format==(std::string(kind)=="dsms"?DmrDataFormat::EtsiUdpText:DmrDataFormat::BaofengHSms));
            assert(x[0].text==(std::string(mode)=="unicode"?u8"Porto șț 📡":std::string(mode)=="one"?"A":"DATA TEST 001"));
            if(std::string(kind)=="dsms")assert(x[0].ipId==0x1234);else assert(x[0].ipId==-1);
            feed(d,p,22000);assert(d.drain().at(0).duplicate);
            for(size_t stop=1;stop<p.size()/12;++stop) {
                d.reset();for(size_t i=0;i<stop;++i)block(d,p,i,100+i*2880);
                d.finish();d.finish();assert(d.drain().empty());
            }
            d.reset();block(d,p,0,100);d.tick(100+DmrDataDecoder::GapTimeout+1);
            for(size_t i=1;i<p.size()/12;++i)block(d,p,i,60000+i*2880);assert(d.drain().empty());
            d.reset();block(d,p,0,100);d.reset();for(size_t i=1;i<p.size()/12;++i)block(d,p,i,100+i*2880);assert(d.drain().empty());
            d.reset();block(d,p,0,100);for(size_t i=2;i<p.size()/12;++i)block(d,p,i,100+i*2880);assert(d.drain().empty());
            for(int changed:{0,1}) {
                d.reset();block(d,p,0,100);for(size_t i=1;i<p.size()/12;++i)block(d,p,i,100+i*2880,0,changed?1:0,changed?3:4);assert(d.drain().empty());
            }
        }
        for(auto mode:{"bad-packet-crc","bad-header-crc","zero-blocks","zero-source"}) {
            d.reset();feed(d,read(path+"/"+kind+"-"+mode+".bin"));assert(d.drain().empty());
        }
        for(auto mode:{"empty","bad-unicode","interior-nul","odd-text"}) {
            d.reset();feed(d,read(path+"/"+kind+"-"+mode+".bin"));auto x=d.drain();
            assert(x.size()==1 && x[0].kind==DmrDataKind::Packet && x[0].text.rfind("Payload (hex): ",0)==0 && x[0].protection==DmrDataProtection::Unknown);
        }
        for(auto mode:{"confirmed","fragmented","wrong-service"}) {
            d.reset();feed(d,read(path+"/"+kind+"-"+mode+".bin"));auto x=d.drain();
            assert(x.size()==1 && x[0].kind==DmrDataKind::Unsupported && x[0].validation==1 && x[0].text.empty());
        }
        auto p=read(path+"/"+kind+"-valid.bin");d.reset();
        const auto before=d.stats().outputDrops;
        for(int i=0;i<40;++i)feed(d,p,100+uint64_t(i)*48000);
        assert(d.drain().size()==32 && d.stats().outputDrops==before+8);
        d.reset();for(size_t i=0;i<p.size()/12;++i){block(d,p,i,100+i*2880,0);block(d,p,i,1540+i*2880,1);}
        auto x=d.drain();assert(x.size()==2 && x[0].slot==1 && x[1].slot==2);
    }
    for(auto mode:{"unknown-address","wrong-destination","extended-port","location-port","opcode","double-nul"}) {
        d.reset();feed(d,read(path+"/dsms-"+mode+".bin"));auto x=d.drain();assert(x.size()==1 && x[0].kind==DmrDataKind::Packet && x[0].text.rfind("Payload (hex): ",0)==0);
    }
    d.reset();feed(d,read(path+"/dsms-bad-padding.bin"));assert(d.drain().at(0).text.rfind("Payload (hex): ",0)==0);
    d.reset();feed(d,read(path+"/dsms-terminated.bin"));assert(d.drain().at(0).text=="DATA TEST 001");
    d.reset();feed(d,read(path+"/dsms-swapped-ipid.bin"));assert(d.drain().at(0).ipId==0x2b00);
    for(auto mode:{"bad-prefix","no-terminator","long-tail","bad-padding"}) {
        d.reset();feed(d,read(path+"/hsms-"+mode+".bin"));auto x=d.drain();assert(x.size()==1 && x[0].kind==DmrDataKind::Packet && x[0].text.rfind("Payload (hex): ",0)==0);
    }
    for(auto mode:{"bitpad-unaligned","dd-format","sarq"}) {
        d.reset();feed(d,read(path+"/hsms-"+mode+".bin"));auto x=d.drain();assert(x.size()==1 && x[0].kind==DmrDataKind::Unsupported && x[0].text.empty());
    }
    d.reset();feed(d,read(path+"/hsms-bitpad-oversize.bin"));assert(d.drain().empty());
    d.reset();feed(d,read(path+"/hsms-bitpad.bin"));assert(d.drain().at(0).text=="DATA TEST 001");
    for(auto blocks:{16,32,63}) {
        auto p=read(path+"/hsms-blocks-"+std::to_string(blocks)+".bin");d.reset();feed(d,p);auto x=d.drain();
        assert(x.size()==1 && x[0].text==std::string((blocks*12-8)/2,'X'));
    }
    d.reset();feed(d,read(path+"/dsms-max.bin"));assert(d.drain().at(0).text==std::string(757,'X'));
    for(auto kind:{"dsms","hsms"})for(auto suffix:{"","-private"})for(bool mobile:{true,false}) {
        auto p=read(path+"/"+kind+(std::string(suffix).empty()?"-valid":"-private")+".bin");
        waveform(p,path+"/generated-"+kind+suffix+(mobile?"-ms.dis":"-bs.dis"),mobile);
    }
    for(auto kind:{"dsms","hsms"})waveform(read(path+"/"+kind+"-unicode.bin"),path+"/generated-"+kind+"-unicode-ms.dis",true);
    // Format transition replaces the old slot assembly; never join senders/formats.
    d.reset();block(d,read(path+"/dsms-valid.bin"),0,100);feed(d,read(path+"/hsms-valid.bin"),2980);
    auto shortOut=d.drain();assert(shortOut.size()==1 && shortOut[0].format==DmrDataFormat::BaofengHSms);
    // Independent BPTC encoder: every single-bit error in both header and block.
    for(int target:{0,1})for(int bit=0;bit<196;++bit) {
        d.reset();for(size_t i=0;i<count;++i)block(d,valid,i,100+i*2880,0,0,3,i==size_t(target)?bit:-1);
        assert(d.drain().at(0).text=="DATA TEST 001");
    }
    // Truncation at every boundary, finite EOF, timeout, reset/gap, missing,
    // re-ordered, repeated blocks, new header, color and input-form changes.
    for(size_t stop=1;stop<count;++stop) {
        d.reset();for(size_t i=0;i<stop;++i)block(d,valid,i,100+i*2880);
        d.finish();d.finish();assert(d.drain().empty());
    }
    d.reset();block(d,valid,0,100);d.tick(100+DmrDataDecoder::GapTimeout+1);
    for(size_t i=1;i<count;++i)block(d,valid,i,60000+i*2880);assert(d.drain().empty());
    d.reset();block(d,valid,0,100);d.reset();for(size_t i=1;i<count;++i)block(d,valid,i,100+i*2880);assert(d.drain().empty());
    d.reset();block(d,valid,0,100);for(size_t i=2;i<count;++i)block(d,valid,i,100+i*2880);assert(d.drain().empty());
    d.reset();block(d,valid,0,100);for(size_t i=1;i<count;++i)block(d,valid,i==1?2:(i==2?1:i),100+i*2880);assert(d.drain().empty());
    d.reset();for(size_t i=0;i<count;++i){block(d,valid,i,100+i*2880);if(i==1)block(d,valid,i,100+i*2880);}assert(d.drain().size()==1);
    d.reset();block(d,valid,0,100);block(d,valid,1,2980);for(size_t i=1;i<count;++i)block(d,valid,i,2980+i*2880);assert(d.drain().empty());
    for(int changed:{0,1}) {
        d.reset();block(d,valid,0,100);for(size_t i=1;i<count;++i)block(d,valid,i,100+i*2880,0,changed?1:0,changed?3:4);assert(d.drain().empty());
    }
    d.reset();for(size_t i=0;i<count;++i){block(d,valid,i,100+i*2880,0);block(d,valid,i,1540+i*2880,1);}out=d.drain();assert(out.size()==2 && out[0].slot==1 && out[1].slot==2);
    d.reset();block(d,valid,0,100);feed(d,read(path+"/wrong-id.bin"),2980);assert(d.drain().size()==1);
    d.reset();uint8_t bad[196];for(auto& b:bad)b=1;d.accept(bad,6,0,3,0,100);assert(d.drain().empty());
    d.reset();block(d,valid,0,100);uint8_t b[196]{};d.accept(b,8,0,3,0,2980);assert(d.drain().at(0).reason==DmrDataReason::Coding);
    d.reset();feed(d,valid,100,0,1);assert(!d.drain().at(0).slotKnown);
    d.reset();const auto oldDrops=d.stats().outputDrops;for(int i=0;i<40;++i)feed(d,valid,100+uint64_t(i)*48000);assert(d.drain().size()==32 && d.stats().outputDrops==oldDrops+8);
    d.reset();assert(d.drain().empty());
    // Review is opt-in, independently bounded, and cannot manufacture verified output.
    d.reset();feed(d,read(path+"/bad-packet-crc.bin"),100);
    assert(d.drain().empty() && d.drainUnverified().empty());
    d.showUnverified(true);d.reset();feed(d,read(path+"/bad-packet-crc.bin"),100);
    auto review=d.drainUnverified();assert(d.drain().empty() && review.size()==1);
    assert(review[0].kind==DmrDataKind::Unverified && review[0].reason==DmrDataReason::PacketCrcFailed);
    assert(!review[0].payload.empty() && review[0].validation==1);
    d.reset();feed(d,read(path+"/bad-header-crc.bin"),100);
    review=d.drainUnverified();assert(d.drain().empty() && review.size()==1);
    assert(review[0].reason==DmrDataReason::HeaderCrcFailed && review[0].payload.size()==12);
    d.reset();uint8_t noise[196];uint32_t seed=42;bool fecSeen=false;
    for(int attempt=0;attempt<32 && !fecSeen;++attempt) {
        for(auto& bit:noise){seed=seed*1664525u+1013904223u;bit=(seed>>31)&1;}
        d.accept(noise,6,0,3,0,100+attempt*2880);
        for(const auto& e:d.drainUnverified())if(e.reason==DmrDataReason::FecFailed){fecSeen=true;assert(e.payload.size()==25);}
    }
    assert(fecSeen && d.drain().empty());
    d.reset();for(int i=0;i<40;++i)feed(d,read(path+"/bad-packet-crc.bin"),100+uint64_t(i)*48000);
    assert(d.drainUnverified().size()==32 && d.drain().empty());
    feed(d,read(path+"/bad-packet-crc.bin"),2000000);d.showUnverified(false);
    assert(d.drainUnverified().empty());d.reset();feed(d,valid,100);
    assert(d.drain().size()==1 && d.drainUnverified().empty());
        waveform(valid,path+"/generated-ms.dis",true);waveform(valid,path+"/generated-bs.dis",false);
    waveform(read(path+"/unicode.bin"),path+"/generated-unicode-ms.dis",true);
    waveform(read(path+"/protected-udt.bin"),path+"/generated-protected-ms.dis",true);
    waveform(read(path+"/length-delimited.bin"),path+"/generated-length-delimited-ms.dis",true);
    waveform(read(path+"/length-delimited.bin"),path+"/generated-length-delimited-bs.dis",false);
    for(auto mode:{"valid","length-delimited"})for(bool mobile:{true,false})
        waveform(read(path+"/private-"+mode+".bin"),path+"/generated-private-"+mode+(mobile?"-ms.dis":"-bs.dis"),mobile);
    for(const std::string mode:{"valid","terminated","void","zero","south-east","bad-nmea","bad-crc","wrong-port","malformed"}) {
        auto packet=read(path+"/gnss-"+mode+".bin");d.reset();feed(d,packet);
        auto out=d.drain();
        if(mode=="bad-crc")assert(out.empty());
        else {assert(out.size()==1);assert((out[0].kind==DmrDataKind::LocationReport)==(mode!="wrong-port"));}
        if(mode=="bad-nmea")assert((out[0].validation&16)==0);
        for(bool mobile:{true,false})waveform(packet,path+"/generated-gnss-"+mode+(mobile?"-ms.dis":"-bs.dis"),mobile);
        d.reset();for(size_t i=0;i<packet.size()/12-1;++i)block(d,packet,i,100+i*2880);
        d.finish();assert(d.drain().empty());
    }
    std::cout<<"PASS: D/H-SMS strict profiles, 6-bit AB/127-block limits, Unicode, malformed/gap/duplicate/EOF/bounds; 256 TMS headers (A0/E0 text, other CRC-valid payloads retained as hex); private E0 length/NUL/integrity/truncation; 392 BPTC corrections; valid/Unicode/long/length-delimited text; optional single NUL; empty/interior/double NUL/odd text retained as raw CRC-valid packets; header/packet CRC admission; inner IP/UDP checksum failures retained as diagnostics; malformed/unsupported/protected; truncation/EOF/timeout/reset/gap/reorder/duplicate; slot/color/form isolation; bounded output\n";
}
