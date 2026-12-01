#include "vfo_consumer.h"

namespace sdr {
namespace {
VfoSettings asVfo(AmSettings s) {
    return {VfoMode::Am, s.offsetHz, s.bandwidthHz, s.agc, s.squelchDbfs};
}
}

AmConsumer::AmConsumer(int64_t channelHz, uint32_t generation, AmSettings settings)
    : AmConsumer(channelHz, generation, settings, kAmQueueBlocks) {}

AmConsumer::AmConsumer(int64_t channelHz, uint32_t generation, AmSettings settings,
                       uint32_t pcmQueueBlocks)
    : vfo_(new VfoConsumer(channelHz, generation, asVfo(settings), pcmQueueBlocks, 0, true)) {}

AmConsumer::~AmConsumer() = default;
ConsumerSpec AmConsumer::spec() const { return vfo_->spec(); }
void AmConsumer::process(const cf32* samples, const BlockMeta& meta) { vfo_->process(samples, meta); }
void AmConsumer::gap(const IqGap& gap) { vfo_->gap(gap); }
void AmConsumer::reconfigure(const BlockMeta& meta) { vfo_->reconfigure(meta); }
uint64_t AmConsumer::configure(uint32_t generation, AmSettings settings) {
    return vfo_->configure(generation, asVfo(settings));
}
bool AmConsumer::read(uint32_t generation, uint64_t minRevision, AmPcmBlock& out) {
    return vfo_->read(generation, minRevision, out);
}
uint64_t AmConsumer::epoch() const { return vfo_->epoch(); }
AmConsumerStats AmConsumer::stats() const { return vfo_->stats(); }

}  // namespace sdr
