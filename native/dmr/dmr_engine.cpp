// SPDX-License-Identifier: GPL-3.0-or-later
#include "dmr_engine.h"
#include "../common/ambe_half_rate.h"
#include <algorithm>
#include <cmath>
#include <cstring>
#include <stdexcept>
namespace zare {
DmrEngine::DmrEngine() { reset(); }
DmrEngine::~DmrEngine() {
    wipe(aesKey.data(),aesKey.size());
}
void DmrEngine::setAesKey(const uint8_t* key,int id) {setKey(key,key?32:0,0x25,id);}
void DmrEngine::setKey(const uint8_t* key,size_t size,int algorithm,int id) {
    wipe(aesKey.data(),aesKey.size());aesKeyId=aesAlgorithm=-1;
    if(key && (!dmrProfileBytes(algorithm) || size!=dmrProfileBytes(algorithm) || id<0 || id>255 ||
                (algorithm==MotorolaBasicPrivacy && id!=0))) {
        reset(next);throw std::invalid_argument("Unsupported DMR key profile or size");
    }
    if(key){std::copy_n(key,size,aesKey.begin());aesKeyId=id;aesAlgorithm=algorithm;}
    reset(next);
}
void DmrEngine::consumeData(uint64_t sample) {
    const auto& b=protocol().dataBurst();
    if(b.generation==dataGeneration)return;dataGeneration=b.generation;
    signals.burst(b.bits,b.type,b.slot,b.color,b.inputKind,sample);
    data.accept(b.bits,b.type,b.slot,b.color,b.inputKind,sample);
    if(b.slot<0 || b.slot>1){for(auto& c:crypto)c={};return;}
    auto& evidence = piEvidence[b.slot];
    if (b.type == 0) evidence = {true, false, sample};
    if(b.type==1 || b.type==2) {
        std::array<uint8_t,12> lc{};
        if(dmrDataPayload(b.bits,lc)) {
            if(b.type==2)calls.terminator(b.slot,sample,b.color,b.inputKind,lc);
            else if(dmrFullLc(lc,1,!evidence.seen)) {
                calls.end(b.slot,sample,DmrCallReason::Replaced);
                // A PI can precede this LC. Retire only evidence from earlier speech.
                if (evidence.voice) evidence = {};
            }
            if (b.type==2 && dmrTerminator(lc) && evidence.voice &&
                !calls.id(b.slot)) evidence = {};
        }
    }
    auto& c=crypto[b.slot];
    // A voice LC header may follow PI before voice, but never preserves an old call.
    if(b.type==1 && !c.started)return;
    c={};
    if(b.type!=0)return;
    std::array<uint8_t,12> p{};
    if(!dmrDataPayload(b.bits,p) || !dmrPrivacyHeader(p,c.header)) {
        ++counters.privacyFailures;return;
    }
    calls.end(b.slot,sample,DmrCallReason::Replaced);
    invalidate(b.slot);
    c.header.color=b.color;c.header.inputKind=b.inputKind;c.headerAt=sample;
    if(dmrKeyBytes(c.header.algorithm) && c.header.manufacturer==0x10)++counters.privacyHeaders;
    else ++counters.privacyFailures;
}
void DmrEngine::cryptoSuperframe(int s,uint64_t sample,const DSDcc::DSDDMR::SlotInfo& info) {
    auto& c=crypto[s];
    c.usable=false;c.stream.clear();
    if(!c.header.valid)return;
    if(c.header.inputKind!=info.inputKind) {c={};return;}
    if(c.started) {
        // Original 48 kHz grid: 360 ms / superframe. A lost sync must not
        // silently reuse a keystream or guess how many superframes elapsed.
        const auto dt=sample-c.superframeAt;
        if(c.lost || info.superframe!=c.superframe+1 || dt<17040 || dt>17520) {
            // Retain protection evidence, never the lost cipher phase. A later
            // clear EMB/LC bit cannot relabel this tracked protected call.
            c.lost=true;c.superframe=info.superframe;c.superframeAt=sample;return;
        }
        c.header.mi=dmrNextVoiceMi(c.header.mi,c.header.algorithm);
    } else if(sample-c.headerAt>48000) {c={};return;}
    c.started=true;c.superframe=info.superframe;c.superframeAt=sample;
    if(c.header.keyId==aesKeyId && c.header.algorithm==aesAlgorithm && dmrKeyBytes(c.header.algorithm) && c.header.manufacturer==0x10) {
        c.stream.start(c.header.mi,aesKey.data(),aesAlgorithm);c.usable=true;
    }
}
DSDcc::DSDDMR::SlotInfo DmrEngine::slotInfo(int s) const {
    auto info=protocol().slotInfo(s);const auto& c=crypto[s];
    // The additional Motorola private LC form is admitted for headerless privacy only.
    if (info.headerlessPrivate && (c.header.valid || piEvidence[s].seen)) {
        info.valid=false;
        info.contextValid=false;
    }
    // CRC-valid PI is independent evidence of protection, even if an unknown
    // algorithm or missing key prevents synthesis. Never report such audio clear.
    if(c.header.valid && c.started && c.superframe==info.superframe && info.valid &&
       c.header.color==info.colorCode &&
       c.header.inputKind==info.inputKind && (!c.bound || c.source==info.source)) info.privacy=1;
    // A PI slot-type observation is also protection evidence even when its
    // payload cannot be recovered. Clear-looking LC/EMB flags must not expose
    // that slot's unauthenticated ciphertext as clear speech.
    if(info.valid && piEvidence[s].seen)info.privacy=1;
    return info;
}
bool DmrEngine::headerless(int s,const DSDcc::DSDDMR::SlotInfo& info) const {
    return info.valid && info.privacy==1 && !crypto[s].header.valid && !piEvidence[s].seen;
}
bool DmrEngine::canDecrypt(int s,const DSDcc::DSDDMR::SlotInfo& info) const {
    const auto& c=crypto[s];
    return c.usable && c.header.valid && info.valid && info.privacy==1 &&
        c.header.keyId==aesKeyId && c.header.algorithm==aesAlgorithm && c.header.target==info.target &&
        c.header.color==info.colorCode && c.header.inputKind==info.inputKind &&
        c.superframe==info.superframe;
}
std::array<int,4> DmrEngine::keyStatus(int s) const {
    const auto& c=crypto[s];int state=0; // waiting for header
    if(c.header.valid) {
        if(!dmrKeyBytes(c.header.algorithm) || c.header.manufacturer!=0x10)state=3;
        else if(aesKeyId<0)state=1;
        else if(aesAlgorithm!=c.header.algorithm)state=6;
        else if(aesKeyId!=c.header.keyId)state=2;
        else if(c.lost)state=5;
        else if(canDecrypt(s,slotInfo(s)))state=4;
    }
    if (headerless(s, slotInfo(s))) state = 7;
    return {c.header.algorithm,c.header.manufacturer,c.header.keyId,state};
}
void DmrEngine::reset(uint64_t first) {
    data.reset();
    calls.endAll(next?next-1:0,DmrCallReason::Reset);
    ++epoch;++counters.resets;output.clear();slots={};next=first;ended=false;
    speechQueue.reset();
    signals={};piEvidence={};cachGeneration=0;
    inputSignature=0;inputGeneration=0;crypto={};dataGeneration=0;
    decoder=std::make_unique<DSDcc::DSDDecoder>();
    decoder->setQuiet();
    decoder->setDecodeMode(DSDcc::DSDDecoder::DSDDecodeNone,true);
    decoder->setDecodeMode(DSDcc::DSDDecoder::DSDDecodeDMR,true);
    decoder->enableMbelib(false);
    for(int s=0;s<2;++s) invalidate(s);
}
void DmrEngine::invalidate(int s) {
    auto& slot=slots[s];
    counters.suppressed+=slot.pending.size();slot.pending.clear();
    slot.identity=false;slot.call=0;
    speechQueue.end(s);
#if ZARE_DMR_BUILTIN_CODEC
    codecs[s].reset();
#endif
}
void DmrEngine::push(const int16_t* pcm,size_t count,uint64_t first) {
    if (ended) throw std::logic_error("DMR input finished; reset before a new source");
    if (!pcm || count==0 || count>MaxInput || first>UINT64_MAX-count)
        throw std::invalid_argument("DMR requires 1..16384 original 48kHz mono samples");
    if (first!=next) reset(first);
    for(size_t n=0;n<count;++n) {
        decoder->run(pcm[n]);
        const auto type=decoder->getStationType();
        const int signature=type==DSDcc::DSDDecoder::DSDBaseStation?1:
            (type==DSDcc::DSDDecoder::DSDMobileStation?2+decoder->getDMRDirectSlot():0);
        // Only voice synchronization establishes the speech input form. A data
        // near-match cannot discard a queued, validated repeater call or reset
        // its predictor. Data boundaries still invalidate LC in the parser.
        const auto sync=decoder->getSyncType();
        const bool voiceSync=sync==DSDcc::DSDDecoder::DSDSyncDMRVoiceP || sync==DSDcc::DSDDecoder::DSDSyncDMRVoiceMS;
        if(signature && voiceSync) {
            if(inputSignature && signature!=inputSignature) {
                data.reset();signals={};piEvidence={};
                calls.endAll(first+n,DmrCallReason::InputChanged);
                speechQueue.reset();
                ++inputGeneration;output.clear();decoder->resetMbeDV1();decoder->resetMbeDV2();
                decoder->resetDMRVoiceContexts();
                for(int s=0;s<2;++s) {invalidate(s);slots[s].contextContinuous=false;crypto[s]={};}
            }
            inputSignature=signature;
        }
        const auto& cach=protocol().cachFragment();
        if(cach.generation!=cachGeneration) {
            cachGeneration=cach.generation;
            signals.cach(cach.lcss,cach.slot,cach.bits,first+n);
        }
        consumeData(first+n);
        for (int s=0;s<2;++s) speechQueue.observe(s,calls.id(s));
        consume(0,first+n);consume(1,first+n);calls.tick(first+n);
        for (int s=0;s<2;++s) speechQueue.observe(s,calls.id(s));
    }
    data.tick(first+count-1);
    next=first+count;counters.samples+=count;
    counters.crcFailures=protocol().checksumFailures();
    counters.signalingFailures=protocol().signalingFailures();
}
void DmrEngine::consume(int s,uint64_t sample) {
    auto info=slotInfo(s);auto& slot=slots[s];
    const bool freshVoice=info.voiceGeneration!=slot.voiceGeneration;
    if(freshVoice) {
        slot.voiceGeneration=info.voiceGeneration;
        slot.voiceValidatedAt=sample;slot.contextContinuous=true;
    }
    if(info.superframe!=slot.superframe) {
        // Preserve codec prediction only if the next validated LC names the
        // same call. Provisional frames cannot enter synthesis before validation.
        counters.suppressed+=slot.pending.size();slot.pending.clear();
        slot.superframe=info.superframe;
        cryptoSuperframe(s,sample,info);
    }
    bool ready=s==0 ? decoder->mbeDVReady1() : decoder->mbeDVReady2();
    if(ready) {
        if(slot.lastReady && sample-slot.lastReady>4320 && sample-slot.voiceValidatedAt>4320)slot.contextContinuous=false;
        slot.lastReady=sample;
        ++counters.frames;
        const unsigned char* bytes=s==0 ? decoder->getMbeDVFrame1() : decoder->getMbeDVFrame2();
        Compressed f;std::copy(bytes,bytes+9,f.bytes.begin());f.sample=sample;f.ordinal=protocol().voiceOrdinal(s);f.pcm=slot.pcm;slot.pcm+=160;
        if(s==0)decoder->resetMbeDV1();else decoder->resetMbeDV2();
        if(slot.pending.size()==18) { invalidate(s);++counters.suppressed;return; }
        slot.pending.push_back(f);
    }
    auto& crypt=crypto[s];
    if(crypt.header.valid && info.valid) {
        if(crypt.bound && (crypt.source!=info.source ||
           crypt.header.target!=info.target || crypt.header.color!=info.colorCode)) {
            crypt={};invalidate(s);
        } else if(crypt.header.target==info.target && crypt.header.color==info.colorCode) {crypt.source=info.source;crypt.bound=true;}
    }
    auto& evidence = piEvidence[s];
    if (evidence.seen) {
        // The existing call timeout is one second on the 48 kHz source clock.
        if (sample - evidence.last >= 48000) evidence = {};
        else if ((ready || freshVoice) && protocol().slotInfo(s).valid && slot.contextContinuous &&
                 sample-slot.voiceValidatedAt<=7*17280) {
            evidence.last = sample;
            evidence.voice = true;
        }
    }
    const bool noHeader = headerless(s,info);
    if((ready || freshVoice) && info.valid && slot.contextContinuous && sample-slot.voiceValidatedAt<=7*17280)
        calls.observe(s,sample,info,false,-1,-1,noHeader);
    const bool bp = aesAlgorithm==MotorolaBasicPrivacy && noHeader;
    const bool decrypt=bp || canDecrypt(s,info);
    // The old diagnostic override is exclusively local to the built-in
    // synthesizer. Codec-off never admits undeciphered protected speech.
    const bool localOverride=ZARE_DMR_BUILTIN_CODEC && ignorePrivacyMute && info.privacy==1;
    if(info.privacy==1 && !localOverride && !decrypt) {
        // Old SO privacy keeps output muted across auxiliary frames. A new SF
        // may hold raw frames until its own LC; no current PI=1 frame is retained.
        if((info.valid || (info.embPrivacy==1 && !crypto[s].usable && aesAlgorithm!=MotorolaBasicPrivacy)) && (slot.identity || !slot.pending.empty())) {
            counters.cryptoWithheld+=slot.pending.size();invalidate(s);
        }
        return;
    }
    if(!info.valid || !slot.contextContinuous || sample-slot.voiceValidatedAt>7*17280 ||
       (info.privacy!=0 && !decrypt && !localOverride)) return;
    if(!slot.identity || slot.source!=info.source || slot.target!=info.target ||
       slot.color!=info.colorCode || slot.group!=info.group) {
        // Keep this superframe's provisional frames, but never its predecessor's
        // predictor/caller association.
#if ZARE_DMR_BUILTIN_CODEC
        codecs[s].reset();
#endif
        ++counters.callStarts;
        slot.call=++nextCall;slot.callStart=slot.pending.empty()?slot.pcm:slot.pending.front().pcm;slot.identity=true;
        slot.source=info.source;slot.target=info.target;slot.color=info.colorCode;slot.group=info.group;
    }
    while(!slot.pending.empty()) {
        admit(s,slot.pending.front(),info);slot.pending.pop_front();
    }
}
void DmrEngine::admit(int s,const Compressed& f,const DSDcc::DSDDMR::SlotInfo& info) {
    auto& slot=slots[s];
    auto recovered=speech::recoverAmbeHalfRate(f.bytes);
    char bits[49]{};
    for (unsigned i=0;i<49;++i) bits[i]=speech::bit(recovered.bits.data(),i);
    wipe(recovered.bits.data(),recovered.bits.size());
    const bool noHeader = headerless(s,info);
    const bool bp = aesAlgorithm==MotorolaBasicPrivacy && noHeader;
    const bool decrypt=bp || canDecrypt(s,info);
    if(decrypt) {
        // The recovered channel bits are still protected until this point.
        if (bp) applyMotorolaBasicPrivacy(bits,aesKey.data());
        else if(!crypto[s].stream.apply(bits,f.ordinal)) {
            wipe(bits,sizeof(bits));++counters.cryptoWithheld;++counters.suppressed;return;
        }
    }
    speech::Unit unit;
    unit.quality=recovered.quality;
    const int b0=(bits[0]<<6)|(bits[1]<<5)|(bits[2]<<4)|(bits[3]<<3)|
                 (bits[37]<<2)|(bits[38]<<1)|bits[39];
    unit.quality.erasure=b0>=120 && b0<=123;
    if (!unit.quality.erasure)
        for (unsigned i=0;i<49;++i) speech::packBit(unit.bits.data(),i,bits[i]);
    calls.observe(s,f.sample,info,decrypt,decrypt?aesKeyId:-1,decrypt?aesAlgorithm:-1,noHeader);
    if(decrypt)++counters.decrypted;
    // Check the protection gate again immediately before submission. The
    // local diagnostic override cannot reach this queue.
    const bool eligible=decrypt || (info.privacy==0 && !piEvidence[s].seen);
    if (eligible) {
        ++counters.admitted;
        DmrSpeechEvent event;
        event.unit=unit;
        event.slot=s+1;
        event.activityId=calls.id(s);
        event.inputSample=f.sample;
        event.pcmIndex=f.pcm-slot.callStart;
        event.protectedVoice=info.privacy==1;
        event.keyApplied=decrypt;
        event.codecCall=slot.call;
        event.source=info.source;event.target=info.target;event.color=info.colorCode;
        event.inputKind=info.inputKind;event.group=info.group;event.slotKnown=info.slotKnown;
        event.noAlgorithmHeader=noHeader;
        event.algorithm=decrypt?aesAlgorithm:-1;event.keyId=decrypt?aesKeyId:-1;
        speechQueue.offer(s,event);
        wipe(event.unit.bits.data(),event.unit.bits.size());
    } else speechQueue.end(s);
#if ZARE_DMR_BUILTIN_CODEC
    const auto result=codecs[s].decode(unit);
    DmrAudio out;out.activityId=calls.id(s);out.slot=s+1;out.source=info.source;out.target=info.target;out.group=info.group;
    out.inputKind=info.inputKind;out.slotKnown=info.slotKnown;out.inputGeneration=inputGeneration;
    out.color=info.colorCode;out.inputSample=f.sample;out.pcmIndex=f.pcm-slot.callStart;out.call=slot.call;out.revision=epoch;
    out.encoded=f.bytes;out.privacy=info.privacy;out.privacyOverride=!decrypt && ignorePrivacyMute && info.privacy==1;
    out.noAlgorithmHeader=noHeader;
    out.algorithm=decrypt?aesAlgorithm:-1;out.decrypted=decrypt;out.keyId=decrypt?aesKeyId:-1;
    static const std::vector<std::vector<int>> fields={
        {0,1,2,3,37,38,39},{4,5,6,7,35},{8,9,10,11,36},
        {12,13,14,15,16,17,18,19,43},{20,21,22,23,40,41,42},
        {24,25,26,27,44},{28,29,30,45},{31,32,33,46},{34,47,48}};
    for(size_t b=0;b<fields.size();++b)
        for(int bit:fields[b])out.parameters[b]=(out.parameters[b]<<1)|bits[bit];
    out.corrections=unit.quality.total;
    out.concealed=result.outcome==speech::Outcome::Concealed || result.outcome==speech::Outcome::Erasure;
    if(out.concealed)++counters.concealed;
    out.pcm=result.pcm;
    if(output.size()==MaxAudio) { output.pop_front();++counters.audioDrops; }
    ++counters.emitted;output.push_back(std::move(out));
#endif
    wipe(unit.bits.data(),unit.bits.size());
    wipe(bits,sizeof(bits));
}
void DmrEngine::finish() {
    data.finish();
    if (ended) return;
    ended=true;calls.endAll(next?next-1:0,DmrCallReason::EndOfInput);
    for(int s=0;s<2;++s) {counters.suppressed+=slots[s].pending.size();slots[s].pending.clear();speechQueue.end(s);}
}
std::vector<DmrAudio> DmrEngine::drain() {
    std::vector<DmrAudio> result(output.begin(),output.end());output.clear();return result;
}
}
