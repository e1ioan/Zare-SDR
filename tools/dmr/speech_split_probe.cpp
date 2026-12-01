// SPDX-License-Identifier: GPL-3.0-or-later
// Test-only compare the exact 235 oracle and both split configurations.
// Synthetic fixture speech and local oracle output must not be redistributed.
#include "dmr_engine.h"
#include <algorithm>
#include <cassert>
#include <fstream>
#include <iomanip>
#include <iostream>
#include <map>
#include <memory>
#include <string>
#ifdef DMR_BASELINE_ORACLE
extern "C" {
#include "mbelib.h"
}
#endif

using namespace zare;
template<typename T> void hex(const T& bytes) {
    for(auto b:bytes) std::cout<<std::hex<<std::setfill('0')<<std::setw(2)<<unsigned(uint8_t(b));
    std::cout<<std::dec;
}
void audio(const DmrAudio& a) {
    std::cout<<"A "<<a.slot<<" "<<a.inputSample<<" "<<a.pcmIndex<<" "<<a.call
             <<" "<<a.activityId<<" "<<a.privacy<<" "<<a.decrypted<<" "<<a.corrections
             <<" "<<a.concealed<<" ";
    for(auto p:a.parameters)std::cout<<p<<",";
    std::cout<<" ";
    for(auto p:a.pcm)std::cout<<std::hex<<std::setfill('0')<<std::setw(4)<<uint16_t(p);
    std::cout<<std::dec<<"\n";
}
void unit(int slot,uint64_t sample,uint64_t pcm,uint64_t activity,bool protectedVoice,
          bool keyed,unsigned first,unsigned total,bool erasure,const std::array<uint8_t,7>& bits) {
    std::cout<<"U "<<slot<<" "<<sample<<" "<<pcm<<" "<<activity<<" "<<protectedVoice
             <<" "<<keyed<<" "<<first<<" "<<total<<" "<<erasure<<" ";
    hex(bits); std::cout<<"\n";
}
#ifdef DMR_BASELINE_ORACLE
void baselineUnit(const DmrAudio& a) {
    // Reconstruct the exact 49 original bits from the oracle's parameter
    // fields, rather than reimplementing production privacy.
    static const std::vector<std::vector<int>> fields={
        {0,1,2,3,37,38,39},{4,5,6,7,35},{8,9,10,11,36},
        {12,13,14,15,16,17,18,19,43},{20,21,22,23,40,41,42},
        {24,25,26,27,44},{28,29,30,45},{31,32,33,46},{34,47,48}};
    std::array<uint8_t,7> bits{};
    bool erasure=a.parameters[0]>=120 && a.parameters[0]<=123;
    if(!erasure)for(size_t n=0;n<fields.size();++n)
        for(size_t b=0;b<fields[n].size();++b) {
            int i=fields[n][b];
            bits[i/8] |= ((a.parameters[n]>>(fields[n].size()-b-1))&1)<<(7-i%8);
        }
    char matrix[4][24];
    DSDcc::DSDDMR::unpackVoice(a.encoded.data(),matrix);
    int first=mbe_eccAmbe3600x2450C0(matrix);
    unit(a.slot,a.inputSample,a.pcmIndex,a.activityId,a.privacy==1,a.decrypted,
         first,a.corrections,erasure,bits);
}
#endif

int main(int argc,char** argv) {
    assert(argc==4 || argc==5);
    std::ifstream f(argv[1],std::ios::binary);assert(f);
    const int profile=std::stoi(argv[2],nullptr,0);
    size_t chunk=std::stoul(argv[3]);assert(chunk && chunk<=DmrEngine::MaxInput);
    DmrEngine e;
    e.enableCallEvents();
    if(argc==5)e.setIgnorePrivacyMute(true);
    if(profile>=0) {
        std::array<uint8_t,32> key{};
        for(unsigned i=0;i<key.size();++i)key[i]=i;
        if(profile==MotorolaBasicPrivacy){key[0]=0xe2;key[1]=0x2d;}
        e.setKey(key.data(),dmrProfileBytes(profile),profile,profile==MotorolaBasicPrivacy?0:7);
    }
#ifndef DMR_BASELINE_ORACLE
    e.enableSpeechUnits(true);
    struct Session {
        uint64_t next=0; int slot=0;
#if ZARE_DMR_BUILTIN_CODEC
        std::unique_ptr<DmrCodec> codec;
        bool journalContinuation=false;
#endif
    };
    std::map<uint64_t,Session> active;
    size_t starts=0,ends=0,units=0;
#if ZARE_DMR_BUILTIN_CODEC
    std::array<uint64_t,2> lastLegacyCall{};
    size_t externalExact=0,externalJournalReset=0;
#endif
#endif
    auto drain=[&] {
#if ZARE_DMR_BUILTIN_CODEC
        std::map<std::pair<int,uint64_t>,DmrAudio> localAudio;
#endif
        for(const auto& a:e.drain()) {
            audio(a);
#if ZARE_DMR_BUILTIN_CODEC
            localAudio.emplace(std::make_pair(a.slot,a.inputSample),a);
#endif
#ifdef DMR_BASELINE_ORACLE
            baselineUnit(a);
#endif
        }
        for(const auto& c:e.drainEvents())
            std::cout<<"C "<<int(c.kind)<<" "<<int(c.reason)<<" "<<c.id<<" "<<c.slot<<" "
                     <<c.sample<<" "<<c.privacy<<" "<<c.decrypted<<" "<<c.algorithm
                     <<" "<<c.source<<" "<<c.target<<" "<<c.color<<" "<<c.group
                     <<" "<<c.slotKnown<<" "<<c.inputKind<<"\n";
#ifndef DMR_BASELINE_ORACLE
        for(auto& event:e.drainSpeech()) {
            const auto& u=event.unit;
            assert(event.revision==e.speechRevision());
            if(event.kind==speech::EventKind::ResetAll) {active.clear();continue;}
            if(event.kind==speech::EventKind::Start) {
                assert(u.token && !active.count(u.token));
                auto& session=active[u.token];
                session.slot=event.slot;
#if ZARE_DMR_BUILTIN_CODEC
                session.codec=std::make_unique<DmrCodec>();
#endif
                ++starts;continue;
            }
            auto& session=active.at(u.token);
            assert(session.slot==event.slot && session.next==u.ordinal);
            if(event.kind==speech::EventKind::End) {active.erase(u.token);++ends;continue;}
            assert(event.kind==speech::EventKind::Unit && u.profile==speech::Profile::DmrAmbe2450);
            assert(!event.protectedVoice || event.keyApplied);
            ++session.next;++units;
            assert(!(u.bits[6]&127) && std::all_of(u.bits.begin()+7,u.bits.end(),[](uint8_t b){return !b;}));
            std::array<uint8_t,7> bits{};
            std::copy_n(u.bits.begin(),7,bits.begin());
            if(u.quality.erasure) assert((bits==std::array<uint8_t,7>{}));
#if ZARE_DMR_BUILTIN_CODEC
            // An independent codec instance per external session matches the
            // locally synthesized PCM when no diagnostic override is active.
            if(argc==4) {
                auto result=session.codec->decode(u);
                const auto& local=localAudio.at({event.slot,event.inputSample});
                if(!u.ordinal)session.journalContinuation=
                    lastLegacyCall[event.slot-1]==local.call;
                lastLegacyCall[event.slot-1]=local.call;
                if(result.pcm==local.pcm)++externalExact;
                else {
                    // 235 can keep one legacy predictor through a journal
                    // timeout. A new transport token explicitly resets its
                    // predictor; that is a different seed/input history.
                    assert(session.journalContinuation);
                    ++externalJournalReset;
                }
                assert(result.token==u.token && result.ordinal==u.ordinal);
            }
#endif
            unit(event.slot,event.inputSample,event.pcmIndex,event.activityId,event.protectedVoice,
                 event.keyApplied,u.quality.first,u.quality.total,u.quality.erasure,bits);
        }
#endif
    };
    uint64_t pos=0;
    std::vector<int16_t> pcm(chunk);
    while(f.read(reinterpret_cast<char*>(pcm.data()),chunk*2) || f.gcount()) {
        size_t count=f.gcount()/2;
        e.push(pcm.data(),count,pos);pos+=count;drain();
    }
    e.finish();drain();
    e.finish();drain();
#ifndef DMR_BASELINE_ORACLE
    assert(active.empty() && starts==ends && !e.speechDrops());
    assert(e.stats().admitted==units);
    if(!ZARE_DMR_BUILTIN_CODEC)assert(e.stats().emitted==0);
    std::cerr<<"units "<<units<<" starts "<<starts<<" ends "<<ends<<" synthesized "<<e.stats().emitted<<"\n";
#if ZARE_DMR_BUILTIN_CODEC
    std::cerr<<"external exact "<<externalExact<<", journal-only predictor-reset differences "
             <<externalJournalReset<<"\n";
#endif
#endif
}
