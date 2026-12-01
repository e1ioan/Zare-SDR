// SPDX-License-Identifier: GPL-3.0-or-later
#include "dmr_iq.h"
#include <algorithm>
#include <cmath>
#include <limits>
#include <stdexcept>
namespace zare {
namespace {
constexpr uint64_t maxClock=uint64_t(INT64_MAX);
bool validBlock(const uint8_t* iq,size_t bytes,uint64_t first) {
    return iq && bytes>0 && bytes%2==0 && bytes<=DmrIqFrontend::MaxComplex*2 && first<=maxClock-bytes/2;
}
}
void DmrIqEngine::start(const DmrIqSource& s,uint64_t first,uint64_t ticket) {
    begin(s, first, ticket, false);
}
void DmrIqEngine::startPcm(const DmrIqSource& s, uint64_t first, uint64_t ticket) {
    begin(s, first, ticket, true);
}
void DmrIqEngine::begin(const DmrIqSource& s, uint64_t first, uint64_t ticket, bool pcm) {
    if(first>maxClock || ticket>maxClock || (haveTicket && ticket<=activeTicket))
        throw std::invalid_argument("DMR IQ source needs a fresh increasing host ticket");
    // Validate and allocate before changing a running epoch.
    s.validate();
    std::unique_ptr<DmrIqFrontend> f;
    if (!pcm) {
        f = std::make_unique<DmrIqFrontend>(s);
        f->reset(first);
    }
    auto d=std::make_unique<DmrEngine>();
    events.clear();dataOutput.clear();reviewOutput.clear();source=s;frontend=std::move(f);decoder=std::move(d);activeTicket=ticket;
    voiceInputGeneration=0;origin=next=first;pcmThrough=0;active=true;ended=false;havePcm=false;haveTicket=true;
    ++epoch;counters.discardedOutputs+=output.size();output.clear();
}
void DmrIqEngine::discontinuity(uint64_t first) {
    dataOutput.clear();reviewOutput.clear();
    decoder->reset();collectEvents();frontend->reset(first);voiceInputGeneration=0;origin=next=first;pcmThrough=0;havePcm=false;++epoch;counters.discardedOutputs+=output.size();output.clear();
}
bool DmrIqEngine::push(const uint8_t* iq,size_t bytes,uint64_t first,uint64_t ticket) {
    if(!active || ended || ticket!=activeTicket) {++counters.staleInput;return false;}
    if(!frontend || !validBlock(iq,bytes,first)) {++counters.rejected;return false;}
    if(first!=next) {++counters.gaps;discontinuity(first);}
    consume(frontend->process(iq,bytes,first));
    ++counters.inputBlocks;
    counters.complexSamples += bytes / 2;
    next = first + bytes / 2;
    return true;
}
bool DmrIqEngine::pushPcm(const DmrDiscriminatorBlock& block, uint64_t inputFirst,
                          uint64_t inputThrough, uint64_t ticket) {
    if (!active || ended || ticket != activeTicket) {
        ++counters.staleInput;
        return false;
    }
    if (frontend || inputFirst != next || inputThrough <= inputFirst ||
        inputThrough > maxClock || inputThrough - inputFirst > DmrIqFrontend::MaxComplex ||
        block.count > block.Capacity || block.first > maxClock - block.count ||
        (block.count && havePcm && block.first != pcmThrough)) {
        ++counters.rejected;
        return false;
    }
    if (block.count) {
        const auto first = dmrIqPosition(source.sampleRate, origin, block.first);
        const auto last = dmrIqPosition(source.sampleRate, origin, block.first + block.count - 1);
        if (!first || !last || last->sample >= inputThrough) {
            ++counters.rejected;
            return false;
        }
    }
    consume(block);
    ++counters.inputBlocks;
    counters.complexSamples += inputThrough - inputFirst;
    next = inputThrough;
    return true;
}
DmrIqPosition DmrIqEngine::position(uint64_t ordinal) const {
    const auto value = dmrIqPosition(source.sampleRate, origin, ordinal);
    if (ordinal >= pcmThrough || !value) throw std::logic_error("DMR observation outside PCM");
    return *value;
}
void DmrIqEngine::consume(const DmrDiscriminatorBlock& block) {
    if(block.count) {
        pcmThrough = block.first + block.count;
        if(!havePcm) {decoder->reset(block.first);havePcm=true;}
        decoder->push(block.pcm.data(),block.count,block.first);
        if(voiceInputGeneration!=decoder->inputRevision()) {
            dataOutput.clear();reviewOutput.clear();
            voiceInputGeneration=decoder->inputRevision();counters.discardedOutputs+=output.size();output.clear();
        }
        collectEvents();
        collectData();
        for(auto& f:decoder->drain()) {
            DmrIqAudio a{std::move(f),source,{},activeTicket,epoch};
            a.observedPosition=position(a.voice.inputSample);
            if(output.size()==DmrEngine::MaxAudio) {output.pop_front();++counters.outputDrops;}
            output.push_back(std::move(a));
            counters.outputHighWater=std::max(counters.outputHighWater,uint64_t(output.size()));
        }
    }
    counters.discriminatorSamples += block.count;
}
void DmrIqEngine::finish(uint64_t ticket) {
    if(active && ticket==activeTicket && !ended) {ended=true;decoder->finish();collectEvents();collectData();}
}
void DmrIqEngine::cancel() {
    dataOutput.clear();reviewOutput.clear();
    events.clear();++epoch;active=false;ended=true;counters.discardedOutputs+=output.size();output.clear();decoder.reset();frontend.reset();
}
std::vector<DmrIqAudio> DmrIqEngine::drain(uint64_t ticket) {
    if(!active || ticket!=activeTicket) {++counters.staleDrains;return {};}
    std::vector<DmrIqAudio> result(output.begin(),output.end());output.clear();return result;
}
std::vector<DmrIqSpeechEvent> DmrIqEngine::drainSpeech(uint64_t ticket) {
    if(!active || ticket!=activeTicket)return {};
    auto pending=decoder->drainSpeech();
    std::vector<DmrIqSpeechEvent> result;
    result.reserve(pending.size());
    for(auto& event:pending) {
        DmrIqSpeechEvent routed{event,{},ticket,epoch};
        if(event.kind==speech::EventKind::Unit) routed.position=position(event.inputSample);
        result.push_back(routed);
        wipe(event.unit.bits.data(),event.unit.bits.size());
        wipe(routed.event.unit.bits.data(),routed.event.unit.bits.size());
    }
    return result;
}
bool DmrIqEngine::current(const DmrIqSpeechEvent& event) const {
    return active && decoder && event.ticket==activeTicket && event.generation==epoch &&
        event.event.revision==decoder->speechRevision();
}
void DmrIqEngine::collectEvents() {
    for(auto& e:decoder->drainEvents()) {
        if(events.size()==DmrCalls::Capacity)throw std::runtime_error("DMR IQ call event capacity exceeded");
        events.push_back({e,position(e.sample),activeTicket});
    }
}
std::vector<DmrIqCallEvent> DmrIqEngine::drainEvents(uint64_t ticket) {
    if(!active || ticket!=activeTicket)return {};
    std::vector<DmrIqCallEvent> result(events.begin(),events.end());events.clear();return result;
}
void DmrIqEngine::collectData() {
    for(auto& e:decoder->drainData()) {
        if(dataOutput.size()==DmrDataDecoder::Capacity){dataOutput.pop_front();++counters.dataOutputDrops;}
        const auto first=position(e.firstSample),last=position(e.lastSample);
        dataOutput.push_back({std::move(e),source,first,last,activeTicket,epoch,decoder->inputRevision()});
    }
    for(auto& e:decoder->drainUnverified()) {
        if(reviewOutput.size()==DmrDataDecoder::Capacity)reviewOutput.pop_front();
        const auto first=position(e.firstSample),last=position(e.lastSample);
        reviewOutput.push_back({std::move(e),source,first,last,activeTicket,epoch,decoder->inputRevision()});
    }
}
std::vector<DmrIqDataEvent> DmrIqEngine::drainData(uint64_t ticket) {
    if(!active || ticket!=activeTicket)return {};
    std::vector<DmrIqDataEvent> result(dataOutput.begin(),dataOutput.end());dataOutput.clear();return result;
}
std::vector<DmrIqDataEvent> DmrIqEngine::drainUnverified(uint64_t ticket) {
    if(!active || ticket!=activeTicket)return {};
    std::vector<DmrIqDataEvent> out(reviewOutput.begin(),reviewOutput.end());reviewOutput.clear();return out;
}
bool DmrIqEngine::current(const DmrIqAudio& frame) const {
    return active && frame.ticket==activeTicket && frame.generation==epoch && decoder && frame.voice.inputGeneration==decoder->inputRevision();
}
bool DmrIqEngine::current(const DmrIqDataEvent& event) const {
    return active && event.ticket==activeTicket && event.generation==epoch && decoder && event.inputGeneration==decoder->inputRevision();
}
}
