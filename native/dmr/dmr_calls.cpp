// SPDX-License-Identifier: GPL-3.0-or-later
#include "dmr_calls.h"
#include "dmr_framing.h"
#include <stdexcept>
#include <algorithm>
namespace zare {
bool dmrFullLc(const std::array<uint8_t,12>& p,int type,bool allowHeaderlessPrivate) {
    return framing::dmrFullLc(p,type,allowHeaderlessPrivate);
}
bool dmrTerminator(const std::array<uint8_t,12>& p){return dmrFullLc(p,2);}
void DmrCalls::emit(DmrCallEvent e) {
    if(!enabled)return;
    if(events.size()==Capacity)throw std::runtime_error("DMR call event capacity exceeded; drain after every input block");
    events.push_back(e);
}
void DmrCalls::end(int s,uint64_t sample,DmrCallReason reason) {
    if(!active[s])return;
    auto e=calls[s];e.kind=DmrCallKind::End;e.reason=reason;e.sample=sample;emit(e);active[s]=false;
}
void DmrCalls::endAll(uint64_t sample,DmrCallReason reason) {for(int s=0;s<2;++s)end(s,sample,reason);}
void DmrCalls::tick(uint64_t sample) {
    for(int s=0;s<2;++s)if(active[s] && sample>=last[s] && sample-last[s]>=48000)
        end(s,sample,DmrCallReason::Timeout);
}
void DmrCalls::observe(int s,uint64_t sample,const DSDcc::DSDDMR::SlotInfo& i,bool decrypted,int keyId,int algorithm,bool noAlgorithmHeader) {
    if(!i.valid || (i.privacy!=0 && i.privacy!=1))return;
    auto& c=calls[s];
    if(active[s] && (c.source!=i.source || c.target!=i.target || c.color!=i.colorCode ||
       c.group!=i.group || c.inputKind!=i.inputKind || c.slotKnown!=i.slotKnown))end(s,sample,DmrCallReason::Replaced);
    const bool starting=!active[s];
    const bool changed=starting || c.noAlgorithmHeader!=noAlgorithmHeader || c.privacy!=i.privacy || (decrypted && !c.decrypted) || (decrypted && (c.keyId!=keyId || c.algorithm!=algorithm));
    if(starting) {c={};c.id=++serial;c.slot=s+1;c.source=i.source;c.target=i.target;c.color=i.colorCode;
        c.group=i.group;c.inputKind=i.inputKind;c.slotKnown=i.slotKnown;}
    // Decrypted means observed keyed output in this activity, not authenticated plaintext.
    if (c.noAlgorithmHeader != noAlgorithmHeader) {
        c.decrypted=false;c.keyId=-1;c.algorithm=-1;
    }
    c.noAlgorithmHeader=noAlgorithmHeader;
    c.privacy=i.privacy;c.decrypted=i.privacy==1 && (c.decrypted||decrypted);if(decrypted){c.keyId=keyId;c.algorithm=algorithm;}else if(i.privacy==0){c.keyId=-1;c.algorithm=-1;}
    c.sample=starting?sample:std::max(c.sample,sample);last[s]=c.sample;active[s]=true;
    if(changed){c.kind=starting?DmrCallKind::Start:DmrCallKind::Update;c.reason=DmrCallReason::ValidatedVoice;emit(c);}
}
void DmrCalls::terminator(int s,uint64_t sample,int color,int inputKind,const std::array<uint8_t,12>& p) {
    if(!active[s] || !dmrFullLc(p,2,calls[s].noAlgorithmHeader))return;
    const auto& c=calls[s];
    const uint32_t target=(uint32_t(p[3])<<16)|(p[4]<<8)|p[5],source=(uint32_t(p[6])<<16)|(p[7]<<8)|p[8];
    if(c.source==source && c.target==target && c.color==color && c.inputKind==inputKind && c.group==((p[0]&0x3f)==0))
        end(s,sample,DmrCallReason::Terminator);
}
std::vector<DmrCallEvent> DmrCalls::drain(){std::vector<DmrCallEvent> out(events.begin(),events.end());events.clear();return out;}
}
