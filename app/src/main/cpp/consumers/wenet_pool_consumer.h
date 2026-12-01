// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once
#include "../pool/consumer.h"
#include "output_signal.h"
#include "stream_boundary.h"
#include "../../../../../native/wenet/wenet_modem.h"
#include "../../../../../native/horus/horus_modem.h"
#include "../../../../../native/balloon/discovery.h"
#include <array>
#include <memory>
namespace sdr {
struct WenetPoolBatch {
    uint64_t epoch=0;
    BlockMeta input;
    uint32_t count=0;
    std::array<balloon::WenetPacket,4> packets{};
    balloon::WenetStats modem;
    std::array<int,4> profiles{};
    int selected=-1;
    uint32_t eligibleMask=0,activeMask=0;
    bool verifiedLock=false;
};
struct WenetPoolProgress {uint32_t generation;uint64_t through;};
struct WenetPoolStats {uint64_t overflowBlocks,overflowComplex,staleBlocks,rejectedBlocks,gaps,knownMissingComplex;};
class WenetPoolConsumer final: public IqConsumer {
public:
    WenetPoolConsumer(balloon::WenetConfig config,int64_t center,uint32_t queueBlocks);
    ConsumerSpec spec() const override {return {};}
    void process(const cf32* samples,const BlockMeta& meta) override;
    void gap(const IqGap& gap) override;
    void reconfigure(const BlockMeta& meta) override;
    bool read(WenetPoolBatch& out);
    uint64_t epoch() const {return continuity_.epoch();}
    bool current(uint64_t epoch) const;
    std::optional<WenetPoolProgress> progress() const;
    WenetPoolStats stats() const;
    OutputSignal& outputSignal() {return signal_;}
    void retire();
private:
    const balloon::WenetConfig config_;
    const int64_t center_;
    const uint32_t queueBlocks_;
    balloon::Discovery discovery_;
    std::array<std::unique_ptr<balloon::WenetModem>,2> modems_;
    std::unique_ptr<balloon::HorusModem> horus_;
    std::unique_ptr<WenetPoolBatch[]> queue_;
    consumer_detail::Continuity continuity_;
    OutputSignal signal_;
    bool reset_=true,resetDiscovery_=true;
    std::atomic<bool> retired_{false};
    std::atomic<uint64_t> read_{0},write_{0},progressSequence_{0},through_{0};
    std::atomic<uint32_t> generation_{0};
    std::atomic<uint64_t> overflow_{0},overflowComplex_{0},stale_{0},rejected_{0},missing_{0};
    void consume(const cf32*,const BlockMeta&);
    void resetAtNextInput();
    void resetCandidates(uint64_t first);
    void decode(const cf32*,size_t,uint64_t,WenetPoolBatch&);
};
}
