// SPDX-License-Identifier: GPL-3.0-or-later
#include "dmr_data.h"
#include "dmr_privacy.h"
#include <algorithm>

namespace zare {
namespace {
uint16_t be16(const uint8_t* b) { return uint16_t(b[0])<<8|b[1]; }
uint32_t be24(const uint8_t* b) { return uint32_t(b[0])<<16|uint32_t(b[1])<<8|b[2]; }
uint32_t crc32(const uint8_t* b,size_t n) {
    uint32_t crc=0;
    // ETSI B.3.9: octets within each 16-bit word are processed LSO first.
    for(size_t i=0;i<n;++i)for(int bit=7;bit>=0;--bit) {
        bool feedback=((crc>>31)^(b[i^1]>>bit))&1;
        crc<<=1;if(feedback)crc^=0x04c11db7U;
    }
    return crc;
}
uint32_t sum16(const uint8_t* b,size_t n,uint32_t sum=0) {
    for(size_t i=0;i<n;i+=2)sum+=(uint16_t(b[i])<<8)|(i+1<n?b[i+1]:0);
    while(sum>>16)sum=(sum&65535)+(sum>>16);
    return sum;
}
bool utf16(const uint8_t* b,size_t n,bool littleEndian,std::string& out) {
    if(n%2)return false;
    auto unit=[&](size_t i){return littleEndian ? uint32_t(b[i])|(uint32_t(b[i+1])<<8) : uint32_t(b[i+1])|(uint32_t(b[i])<<8);};
    for(size_t i=0;i<n;i+=2) {
        uint32_t cp=unit(i);
        if(cp>=0xd800 && cp<=0xdbff) {
            if(i+3>=n)return false;uint32_t low=unit(i+2);
            if(low<0xdc00 || low>0xdfff)return false;
            cp=0x10000+((cp-0xd800)<<10)+(low-0xdc00);i+=2;
        } else if(cp>=0xdc00 && cp<=0xdfff)return false;
        if(cp==0 || (cp<32 && cp!=9 && cp!=10 && cp!=13) || cp==127)return false;
        if(cp<128)out.push_back(char(cp));
        else if(cp<2048){out.push_back(char(0xc0|(cp>>6)));out.push_back(char(0x80|(cp&63)));}
        else if(cp<65536){out.push_back(char(0xe0|(cp>>12)));out.push_back(char(0x80|((cp>>6)&63)));out.push_back(char(0x80|(cp&63)));}
        else {out.push_back(char(0xf0|(cp>>18)));out.push_back(char(0x80|((cp>>12)&63)));out.push_back(char(0x80|((cp>>6)&63)));out.push_back(char(0x80|(cp&63)));}
    }
    return !out.empty();
}
// Only application profiles demonstrated by the handheld and explicit protocol
// selectors. Unknown bytes remain Packet/Unknown; no opportunistic text preview.
bool shortApplication(DmrDataEvent& e) {
    const auto& p=e.payload;const size_t n=p.size();
    e.kind=DmrDataKind::Packet;e.reason=DmrDataReason::Application;
    size_t first=0,length=0;bool littleEndian=false;
    DmrDataFormat format=DmrDataFormat::Unknown;
    // Qualified DM-32UV compressed UDP envelope: explicit ports 10110/10110.
    // Native records inner checksum status after outer CRC admission. Portable Kotlin validates
    // RMC semantics before exposing typed coordinates. No scanning arbitrary text.
    if(e.dpf==2 && e.sap==3 && n>=9 && p[2]==0 && !e.group &&
       p[3]==0 && p[4]==0 && be16(p.data()+5)==10110 && be16(p.data()+7)==10110) {
        e.format=DmrDataFormat::NmeaRmc;
        std::string sentence(p.begin()+9,p.end());
        if(std::any_of(sentence.begin(),sentence.end(),[](unsigned char c){return c>127;}))return true;
        // The outer packet CRC has already verified these exact bytes. Inner
        // NMEA checksum/format defects must not suppress a received message.
        std::string checked=sentence;
        while(!checked.empty() && (checked.back()==0 || checked.back()=='\r' || checked.back()=='\n'))checked.pop_back();
        bool checksumValid=false;
        auto hex=[](char c)->int {return c>='0'&&c<='9'?c-'0':c>='A'&&c<='F'?c-'A'+10:c>='a'&&c<='f'?c-'a'+10:-1;};
        const auto star=checked.rfind('*');
        if(!checked.empty() && checked[0]=='$' && star!=std::string::npos && star+3==checked.size()) {
            const int hi=hex(checked[star+1]),lo=hex(checked[star+2]);unsigned sum=0;bool ascii=true;
            for(size_t i=1;i<star;++i) {const auto c=static_cast<unsigned char>(checked[i]);ascii&=c>=32&&c<=126&&c!='$'&&c!='*';sum^=c;}
            checksumValid=ascii && hi>=0 && lo>=0 && sum==unsigned(hi*16+lo);
        }
        e.kind=DmrDataKind::LocationReport;e.reason=DmrDataReason::None;
        e.protection=DmrDataProtection::Clear;if(checksumValid)e.validation|=16;
        e.ipId=be16(p.data());e.text=sentence;return true;
    }
    if(e.dpf==2 && e.sap==3) {
        // ETSI TS102361-3 7.2.3: opcode00, radio source, radio/private or group
        // destination, compact source/destination port1 (=5016 UTF-16BE text).
        // Extended ports, Ethernet/vendor address mappings and other opcodes
        // are intentionally unsupported. Do not synthesize IP/UDP checksums.
        if(n<7 || p[2]!=(e.group?2:0) || p[3]!=1 || p[4]!=1)return true;
        e.ipId=be16(p.data()); // Preserve network-order wire value; never guess an endian repair.
        first=5;length=n-first;
        if(length>=2 && p[n-2]==0 && p[n-1]==0)length-=2;
        format=DmrDataFormat::EtsiUdpText;
    } else if(e.dpf==13 && e.sap==10) {
        // Observed Baofeng H-SMS DD0 binary profile: two zero bytes, UTF-16LE,
        // terminal zero code unit, then only zero fill in the last block.
        // The RF tail is not qualified yet. A nonzero/unrecognized tail is
        // unsupported, even if its prefix looks like text. Never skip it.
        if(n<6 || p[0]!=0 || p[1]!=0 || n%2)return true;
        first=2;size_t end=first;
        while(end+1<n && (p[end]!=0 || p[end+1]!=0))end+=2;
        if(end+1>=n || n-end-2>11)return true;
        for(size_t i=end+2;i<n;++i)if(p[i])return true;
        length=end-first;littleEndian=true;format=DmrDataFormat::BaofengHSms;
    } else return true;
    std::string text;
    if(!utf16(p.data()+first,length,littleEndian,text))return true;
    e.kind=DmrDataKind::Message;e.protection=DmrDataProtection::Clear;
    e.format=format;e.reason=DmrDataReason::None;e.text=std::move(text);return true;
}
// Strict observed DM-32UV M-SMS profile, not a catch-all byte-to-text decoder.
bool application(DmrDataEvent& e) {
    if(e.sap!=4)return shortApplication(e);
    const auto& p=e.payload;const size_t n=p.size();
    if(n<28 || p[0]!=0x45 || be16(p.data()+2)!=n || !p[8] || p[9]!=17 ||
       (be16(p.data()+6)&0xbfff))return false;
    if(sum16(p.data(),20)==65535)e.validation|=4;e.format=DmrDataFormat::Ipv4;e.ipId=be16(p.data()+4);
    const auto* u=p.data()+20;size_t un=n-20;
    if(be16(u+4)!=un)return false;
    if(be16(u+6)) {
        uint32_t sum=sum16(p.data()+12,8);sum+=17+un;
        if(sum16(u,un,sum)==65535)e.validation|=8;
    }
    e.kind=DmrDataKind::Packet;
    if(be16(u)!=4007 || be16(u+2)!=4007){e.reason=DmrDataReason::Application;return true;}
    const auto* t=u+8;const size_t tn=un-8;
    // Supported text headers: A0 and E0 (application ACK requested). No ACK
    // is sent by this receiver. No optional address, two extension bytes,
    // 5-bit sequence, UTF-16LE encoding 04 and CRLF prefix. The validated
    // IP/UDP/TMS lengths delimit the text; one terminal NUL is optional.
    if(tn<12 || be16(t)!=tn-2 || (t[2]!=0xa0 && t[2]!=0xe0) || t[3]!=0 ||
       (t[4]&0xe0)!=0x80 || t[5]!=4 || t[6]!=13 || t[7]!=0 ||
       t[8]!=10 || t[9]!=0) {
        e.reason=DmrDataReason::Application;return true;
    }
    size_t textBytes=tn-10;
    if(t[tn-2]==0 && t[tn-1]==0)textBytes-=2;
    std::string text;
    if(!utf16(t+10,textBytes,true,text)){e.reason=DmrDataReason::Application;return true;}
    e.kind=DmrDataKind::Message;e.format=DmrDataFormat::MotorolaTms;
    e.protection=DmrDataProtection::Clear;
    e.messageSequence=t[4]&31;e.text=std::move(text);return true;
}
}
void DmrDataDecoder::discard(Assembly& a) {
    if(a.active)++counters.incomplete;
    a={};
}
void DmrDataDecoder::reset() {
    review.clear();
    for(auto& a:assemblies)discard(a);
    counters.discardedEvents+=output.size();output.clear();recent={};recentWrite=0;haveClock=false;lastClock=0;lastInputKind=-1;
}
void DmrDataDecoder::finish() { for(auto& a:assemblies)discard(a); }
void DmrDataDecoder::tick(uint64_t sample) {
    if(haveClock && sample<lastClock)reset();
    haveClock=true;lastClock=sample;
    for(auto& a:assemblies)if(a.active &&
        (sample-a.meta.lastSample>GapTimeout || sample-a.meta.firstSample>AssemblyTimeout)) {
        ++counters.timeouts;discard(a);
    }
}
void DmrDataDecoder::emit(DmrDataEvent e) {
    if(output.size()==Capacity){output.pop_front();++counters.outputDrops;}
    output.push_back(std::move(e));
}
void DmrDataDecoder::accept(const uint8_t (&air)[196],int type,int slot,int color,int inputKind,uint64_t sample) {
    tick(sample);
    if(slot<0 || slot>1 || color<0 || color>15 || inputKind<0 || inputKind>2) {
        for(auto& a:assemblies)discard(a);return;
    }
    if(lastInputKind>=0 && lastInputKind!=inputKind)for(auto& a:assemblies)discard(a);
    lastInputKind=inputKind;
    auto& a=assemblies[slot];
    // Non-addressed continuation bursts belong ONLY to the current validated
    // header on this physical stream/slot. Never resurrect a replaced header.
    if(a.active && (a.meta.color!=color || a.meta.inputKind!=inputKind))discard(a);
    if(type!=6 && type!=7 && type!=8 && type!=10) {discard(a);return;}
    if(type==8 || type==10) {
        if(a.active){auto e=a.meta;e.kind=DmrDataKind::Unsupported;e.reason=DmrDataReason::Coding;
            e.lastSample=sample;++counters.unsupported;emit(std::move(e));discard(a);}return;
    }
    std::array<uint8_t,12> p{};
    if(!dmrDataPayload(air,p)){
        if(reviewEnabled) {
            DmrDataEvent e;e.kind=DmrDataKind::Unverified;e.reason=DmrDataReason::FecFailed;
            e.firstSample=e.lastSample=sample;e.slot=slot+1;e.slotKnown=inputKind!=1;e.color=color;e.inputKind=inputKind;e.dpf=type;
            e.payload.assign(25,0);for(int i=0;i<196;++i)e.payload[i/8]|=(air[i]&1)<<(7-i%8);
            unverified(std::move(e));
        }
        ++counters.fecFailures;discard(a);return;
    }
    if(type==6) {
        discard(a);
        if(be16(p.data()+10)!=(dmrDataCrc(p.data(),10)^0xcccc)) {
            if(reviewEnabled){DmrDataEvent e;e.kind=DmrDataKind::Unverified;e.reason=DmrDataReason::HeaderCrcFailed;
                e.firstSample=e.lastSample=sample;e.slot=slot+1;e.slotKnown=inputKind!=1;e.color=color;e.inputKind=inputKind;e.dpf=type;
                e.addressesKnown=true;e.destination=be24(p.data()+2);e.source=be24(p.data()+5);e.payload.assign(p.begin(),p.end());unverified(std::move(e));}
            ++counters.headerCrcFailures;return;
        }
        ++counters.headers;DmrDataEvent e;
        e.firstSample=e.lastSample=sample;e.slot=slot+1;e.slotKnown=inputKind!=1;e.color=color;
        e.inputKind=inputKind;e.dpf=p[0]&15;e.sap=e.dpf==15?p[0]>>4:p[1]>>4;
        e.validation=1;
        if(e.dpf!=15) {e.addressesKnown=true;e.group=p[0]&128;e.destination=be24(p.data()+2);e.source=be24(p.data()+5);}
        size_t blocks=0,pad=0;
        if(e.dpf==0 && (p[9]&64)) {e.protection=DmrDataProtection::Protected;e.reason=DmrDataReason::Protected;}
        else if(e.dpf==2) {
            if(e.sap!=4 && e.sap!=3)e.reason=DmrDataReason::Service;
            else if(p[9]!=0 || !(p[8]&128))e.reason=DmrDataReason::Fragmentation;
            blocks=p[8]&127;pad=((p[0]&16)?16:0)+(p[1]&15);
            if(e.reason==DmrDataReason::None && (p[0]&0x60)){++counters.malformed;return;}
        } else if(e.dpf==13) {
            // AB is six bits: bits5..4 of byte0 followed by bits3..0 of byte1.
            blocks=(p[0]&0x30)|(p[1]&15);pad=p[9]/8;
            if(e.sap!=10)e.reason=DmrDataReason::Service;
            else if((p[0]&0x40) || (p[8]&2))e.reason=DmrDataReason::PacketFormat; // confirmed/SARQ
            else if(!(p[8]&1))e.reason=DmrDataReason::Fragmentation;
            else if((p[8]>>2)!=0)e.reason=DmrDataReason::Application; // only observed DD0 profile
            else if(p[9]%8)e.reason=DmrDataReason::Coding; // byte-aligned text profile only
        } else e.reason=DmrDataReason::PacketFormat;
        if(e.reason!=DmrDataReason::None) {++counters.unsupported;emit(std::move(e));return;}
        if(!e.source || !e.destination || !blocks || blocks>MaxBlocks || pad>=blocks*12-4) {
            ++counters.malformed;return;
        }
        a.active=true;a.meta=std::move(e);a.blocks=blocks;a.padding=pad;return;
    }
    if(!a.active)return;
    const auto dt=sample-a.meta.lastSample;
    if(!dt && a.received && std::equal(p.begin(),p.end(),a.bytes.begin()+(a.received-1)*12))return;
    // One slot repeats every 60 ms. Unconfirmed blocks have no serial number;
    // source-clock cadence plus complete CRC are mandatory, not content guesses.
    if(dt<2736 || dt>3024){++counters.sequenceFailures;discard(a);return;}
    std::copy(p.begin(),p.end(),a.bytes.begin()+a.received*12);
    ++a.received;a.meta.lastSample=sample;
    if(a.received==a.blocks)complete(a);
}
void DmrDataDecoder::complete(Assembly& a) {
    const size_t n=a.received*12;const auto* p=a.bytes.data();
    const uint32_t received=uint32_t(p[n-4])|uint32_t(p[n-3])<<8|uint32_t(p[n-2])<<16|uint32_t(p[n-1])<<24;
    if(crc32(p,n-4)!=received){
        if(reviewEnabled){auto e=a.meta;e.kind=DmrDataKind::Unverified;e.reason=DmrDataReason::PacketCrcFailed;e.dpf=7;
            e.payload.assign(p,p+n);unverified(std::move(e));}
        ++counters.packetCrcFailures;discard(a);return;
    }
    bool paddingValid=true;
    for(size_t i=n-4-a.padding;i<n-4;++i)if(p[i])paddingValid=false;
    auto e=a.meta;e.validation|=2;
    e.payload.assign(p,p+n-4-(paddingValid?a.padding:0));a={};
    if(!paddingValid || !application(e)) {
        e.kind=DmrDataKind::Packet;e.reason=DmrDataReason::Application;e.text.clear();
    }
    // Every complete CRC-valid packet is observable, including unrecognized or
    // malformed applications. Do not reinterpret opaque bytes as plaintext.
    if(e.text.empty()) {
        static constexpr char hex[]="0123456789abcdef";
        e.text="Payload (hex): ";
        for(auto byte:e.payload){e.text+=hex[byte>>4];e.text+=hex[byte&15];}
    }
    ++counters.packets;
    if(e.kind==DmrDataKind::Message)++counters.messages;
    else if(e.kind!=DmrDataKind::LocationReport)++counters.unsupported;
    for(const auto& r:recent)if(r.valid && e.lastSample>=r.event.lastSample &&
        e.lastSample-r.event.lastSample<=GapTimeout && e.slot==r.event.slot &&
        e.inputKind==r.event.inputKind && e.color==r.event.color && e.source==r.event.source &&
        e.destination==r.event.destination && e.group==r.event.group && e.dpf==r.event.dpf &&
        e.sap==r.event.sap && e.format==r.event.format && e.payload==r.event.payload) {
        e.duplicate=true;++counters.duplicates;break;
    }
    recent[recentWrite]={true,e};recentWrite=(recentWrite+1)%recent.size();emit(std::move(e));
}
std::vector<DmrDataEvent> DmrDataDecoder::drain() {
    std::vector<DmrDataEvent> result(output.begin(),output.end());output.clear();return result;
}
}
