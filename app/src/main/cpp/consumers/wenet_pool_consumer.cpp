// SPDX-License-Identifier: GPL-3.0-or-later
#include "wenet_pool_consumer.h"
#include "../pool/iq_convert.h"
#include "../pool/iq_pool.h"
#include <stdexcept>
namespace sdr {
namespace {
uint32_t checkedQueue(uint32_t n) {
    if(!n || n>IqPool::Config::kMaxSlots) throw std::invalid_argument("Invalid Wenet queue depth");
    return n;
}
}
WenetPoolConsumer::WenetPoolConsumer(balloon::WenetConfig config,int64_t center,uint32_t queueBlocks):
    config_(config),center_(center),queueBlocks_(checkedQueue(queueBlocks)),discovery_(config),
    queue_(std::make_unique<WenetPoolBatch[]>(queueBlocks_)) {
    for(int p=0;p<3;++p) if(discovery_.eligibleMask()&(1u<<p)) {
        auto c=config;c.profile=static_cast<balloon::WenetProfile>(p);
        c.usableBandwidthHz=std::min(double(c.inputRate),c.usableBandwidthHz);
        if(p==2)horus_=std::make_unique<balloon::HorusModem>(c);
        else modems_[p]=std::make_unique<balloon::WenetModem>(c);
    }
}
void WenetPoolConsumer::resetCandidates(uint64_t first) {
    for(auto& modem:modems_)if(modem)modem->gap(first);
    if(horus_)horus_->gap(first);
}
void WenetPoolConsumer::decode(const cf32* samples,size_t count,uint64_t first,WenetPoolBatch& batch) {
    // All candidates see the same interval before arbitration. Earliest verified
    // sample wins, with Classic, v2, Horus as the stable equal-sample tie-break.
    std::array<std::array<balloon::WenetPacket,4>,3> packets{};
    std::array<size_t,3> counts{};
    std::array<uint64_t,3> firstVerified{UINT64_MAX,UINT64_MAX,UINT64_MAX};
    for(int p=0;p<3;++p)if(discovery_.activeMask()&(1u<<p)) {
        if(p==2)horus_->push(samples,count,first);else modems_[p]->push(samples,count,first);
        balloon::WenetPacket packet;
        while(p==2?horus_->pop(packet):modems_[p]->pop(packet)) {
            if(counts[p]==4)throw std::runtime_error("Balloon candidate output bound exceeded");
            packets[p][counts[p]++]=packet;
            firstVerified[p]=std::min(firstVerified[p],packet.throughSample);
        }
    }
    const int winner=discovery_.winner(firstVerified);
    if(winner>=0) for(size_t i=0;i<counts[winner];++i) {
        const auto& packet=packets[winner][i];
        if(!discovery_.verified(winner,packet.throughSample))continue;
        if(batch.count==batch.packets.size())throw std::runtime_error("Balloon output bound exceeded");
        batch.profiles[batch.count]=winner;batch.packets[batch.count++]=packet;
    }
}
void WenetPoolConsumer::gap(const IqGap& value) {
    continuity_.gap(value);reset_=true;
    if(value.missing) missing_.fetch_add(value.missing->end-value.missing->first,std::memory_order_relaxed);
    signal_.notify();
}
void WenetPoolConsumer::reconfigure(const BlockMeta& meta) {
    continuity_.reconfigure(meta);reset_=resetDiscovery_=true;signal_.notify();
}
void WenetPoolConsumer::resetAtNextInput() {
    if(!reset_) continuity_.advance();
    reset_=true;
}
void WenetPoolConsumer::process(const cf32* samples,const BlockMeta& meta) {
    if(retired_.load(std::memory_order_acquire)) return;
    consume(samples,meta);
    progressSequence_.fetch_add(1);
    generation_.store(meta.generation);through_.store(meta.first+meta.count);
    progressSequence_.fetch_add(1);signal_.notify();
}
void WenetPoolConsumer::consume(const cf32* samples,const BlockMeta& meta) {
    if(!samples || !meta.count || meta.count>kMaxIqComplex || meta.sampleRate!=config_.inputRate ||
        meta.centerHz!=center_ || meta.first>uint64_t(INT64_MAX)-meta.count) {
        rejected_.fetch_add(1,std::memory_order_relaxed);resetAtNextInput();return;
    }
    const auto pos=write_.load(std::memory_order_relaxed);
    if(pos-read_.load(std::memory_order_acquire)==queueBlocks_) {
        overflow_.fetch_add(1,std::memory_order_relaxed);
        overflowComplex_.fetch_add(meta.count,std::memory_order_relaxed);
        resetAtNextInput();return;
    }
    if(reset_) {if(resetDiscovery_)discovery_.reset();resetCandidates(meta.first);reset_=resetDiscovery_=false;}
    auto& batch=queue_[pos%queueBlocks_];batch.epoch=epoch();batch.input=meta;batch.count=0;
    size_t consumed=0;
    while(consumed<meta.count) {
        const uint64_t first=meta.first+consumed;
        if(discovery_.advance(first))resetCandidates(first);
        const size_t count=std::min(uint64_t(meta.count-consumed),discovery_.deadline()-first);
        decode(samples+consumed,count,first,batch);consumed+=count;
        if(discovery_.advance(meta.first+consumed))resetCandidates(meta.first+consumed);
    }
    batch.selected=discovery_.selected();batch.eligibleMask=discovery_.eligibleMask();
    batch.activeMask=discovery_.activeMask();batch.verifiedLock=discovery_.verifiedLock();
    batch.modem={};
    for(int p=0;p<3;++p)if(discovery_.activeMask()&(1u<<p)) {
        const auto& m=p==2?horus_->stats():modems_[p]->stats();
        batch.modem.packets+=m.packets;batch.modem.crcFailures+=m.crcFailures;
        batch.modem.fecFailures+=m.fecFailures;batch.modem.parityUnconverged+=m.parityUnconverged;
        batch.modem.correctedBits+=m.correctedBits;batch.modem.gaps+=m.gaps;batch.modem.outputDrops+=m.outputDrops;
        if(batch.selected==p){batch.modem.offsetEstimateHz=m.offsetEstimateHz;batch.modem.ebNoEstimateDb=m.ebNoEstimateDb;}
    }
    batch.modem.locked=batch.verifiedLock;
    write_.store(pos+1,std::memory_order_release);continuity_.published();
}
bool WenetPoolConsumer::current(uint64_t requested) const {
    return requested && !retired_.load(std::memory_order_acquire) && requested==epoch();
}
void WenetPoolConsumer::retire() {retired_.store(true,std::memory_order_release);signal_.notify();}
bool WenetPoolConsumer::read(WenetPoolBatch& out) {
    auto pos=read_.load(std::memory_order_relaxed);
    const auto end=write_.load(std::memory_order_acquire);
    while(pos<end) {
        const auto& batch=queue_[pos%queueBlocks_];const auto e=batch.epoch;
        const bool copied=current(e);if(copied) out=batch;
        read_.store(++pos,std::memory_order_release);
        if(copied && current(e)) return true;
        stale_.fetch_add(1,std::memory_order_relaxed);
    }
    return false;
}
std::optional<WenetPoolProgress> WenetPoolConsumer::progress() const {
    const auto seq=progressSequence_.load();if(!seq || seq%2)return {};
    const WenetPoolProgress p{generation_.load(),through_.load()};
    return progressSequence_.load()==seq?std::optional<WenetPoolProgress>(p):std::nullopt;
}
WenetPoolStats WenetPoolConsumer::stats() const {
    return {overflow_.load(),overflowComplex_.load(),stale_.load(),rejected_.load(),continuity_.gaps(),missing_.load()};
}
}
