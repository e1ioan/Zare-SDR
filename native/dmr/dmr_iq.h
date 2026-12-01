// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once
#include "dmr_engine.h"
#include "dmr_iq_frontend.h"

namespace zare {
struct DmrIqAudio {
    DmrAudio voice;
    DmrIqSource source;
    DmrIqPosition observedPosition;
    uint64_t ticket=0, generation=0;
};
struct DmrIqCallEvent {DmrCallEvent event;DmrIqPosition position;uint64_t ticket=0;};
struct DmrIqSpeechEvent {
    DmrSpeechEvent event;
    DmrIqPosition position{};
    uint64_t ticket=0,generation=0;
};
struct DmrIqDataEvent {
    DmrDataEvent event;
    DmrIqSource source;
    DmrIqPosition firstPosition, lastPosition;
    uint64_t ticket=0, generation=0, inputGeneration=0;
};
struct DmrIqStats {
    uint64_t inputBlocks=0, complexSamples=0, discriminatorSamples=0;
    uint64_t gaps=0, rejected=0, staleInput=0, staleDrains=0, outputDrops=0;
    uint64_t discardedOutputs=0, outputHighWater=0;
    uint64_t dataOutputDrops=0;
};
// Worker-thread-only core. This class owns no thread, device, audio output or
// asynchronous input queue. The integration host must copy/offer to its bounded
// worker and recheck ticket/generation immediately before delivering output.
class DmrIqEngine {
public:
    // Host tickets are nonnegative signed-64 revisions, strictly increasing
    // per instance (including after cancel/EOF); retired tickets cannot recur.
    void setIgnorePrivacyMute(bool value) {++epoch;dataOutput.clear();reviewOutput.clear();counters.discardedOutputs+=output.size();output.clear();if(decoder)decoder->setIgnorePrivacyMute(value);}
    void setKey(const uint8_t* key,size_t size,int algorithm,int id) {++epoch;dataOutput.clear();reviewOutput.clear();counters.discardedOutputs+=output.size();output.clear();if(decoder)decoder->setKey(key,size,algorithm,id);}
    void setAesKey(const uint8_t* key,int id) {setKey(key,key?32:0,0x25,id);}
    void start(const DmrIqSource& source,uint64_t first,uint64_t ticket);
    // PCM mode consumes owned output from one uninterrupted pool epoch.
    void startPcm(const DmrIqSource& source, uint64_t origin, uint64_t ticket);
    bool pushPcm(const DmrDiscriminatorBlock& block, uint64_t inputFirst,
                 uint64_t inputThrough, uint64_t ticket);
    bool push(const uint8_t* iq,size_t bytes,uint64_t first,uint64_t ticket);
    void finish(uint64_t ticket);
    void cancel();
    std::vector<DmrIqAudio> drain(uint64_t ticket);
    void enableSpeechUnits(bool value) {if(decoder)decoder->enableSpeechUnits(value);}
    std::vector<DmrIqSpeechEvent> drainSpeech(uint64_t ticket);
    uint64_t speechRevision() const {return decoder?decoder->speechRevision():0;}
    uint64_t speechDrops() const {return decoder?decoder->speechDrops():0;}
    // Queue currency only. The asynchronous response owner additionally checks
    // token lifecycle, exact outstanding ordinal and connection generation.
    bool current(const DmrIqSpeechEvent& event) const;
    void enableCallEvents() {if(decoder)decoder->enableCallEvents();}
    std::vector<DmrIqCallEvent> drainEvents(uint64_t ticket);
    std::vector<DmrIqDataEvent> drainData(uint64_t ticket);
    void showUnverified(bool value) {if(decoder)decoder->showUnverified(value);if(!value)reviewOutput.clear();}
    std::vector<DmrIqDataEvent> drainUnverified(uint64_t ticket);
    DmrDataStats dataStats() const {return decoder?decoder->dataStats():DmrDataStats{};}
    std::array<int,4> keyStatus(int s) const {return decoder?decoder->keyStatus(s):std::array<int,4>{-1,-1,-1,0};}
    bool current(const DmrIqAudio& frame) const;
    bool current(const DmrIqDataEvent& event) const;
    std::array<DSDcc::DSDDMR::SlotInfo,2> slotStatus() const {
        if(!decoder)return {};
        return {decoder->slotInfo(0),decoder->slotInfo(1)};
    }
    const DmrSignalling* signalling(uint64_t ticket) const {
        return active && havePcm && ticket==activeTicket ? &decoder->signalling() : nullptr;
    }
    DmrIqPosition position(uint64_t ordinal) const;
    uint64_t voiceInputRevision() const { return decoder?decoder->inputRevision():0; }
    DmrStats voiceStats() const { return decoder ? decoder->stats() : DmrStats{}; }
    uint64_t generation() const { return epoch; }
    const DmrIqStats& stats() const { return counters; }
private:
    DmrIqSource source;
    std::unique_ptr<DmrIqFrontend> frontend;
    std::unique_ptr<DmrEngine> decoder;
    std::deque<DmrIqAudio> output;
    std::deque<DmrIqCallEvent> events;
    std::deque<DmrIqDataEvent> dataOutput, reviewOutput;
    void begin(const DmrIqSource&, uint64_t first, uint64_t ticket, bool pcm);
    void consume(const DmrDiscriminatorBlock&);
    void collectEvents();
    void collectData();
    DmrIqStats counters;
    uint64_t activeTicket=0, epoch=0, next=0, voiceInputGeneration=0;
    uint64_t origin=0, pcmThrough=0;
    bool active=false, ended=false, havePcm=false, haveTicket=false;
    void discontinuity(uint64_t first);
};
}
