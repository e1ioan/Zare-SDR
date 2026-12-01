#include "acars_consumer.h"

#include "../pool/iq_convert.h"
#include "../pool/iq_pool.h"

#include <algorithm>
#include <limits>
#include <stdexcept>
#include <utility>

namespace sdr {
namespace {
AcarsPoolPlan checkedPlan(AcarsPoolPlan plan) {
    if (plan.id.empty() || plan.id.size() > 320 || !plan.count ||
        plan.count > plan.channelsHz.size()) {
        throw std::invalid_argument("Invalid ACARS plan");
    }
    for (uint32_t i = 0; i < plan.count; ++i) {
        const auto frequency = plan.channelsHz[i];
        const auto end = plan.channelsHz.begin() + i;
        if (frequency < 118000000 || frequency > 137000000 ||
            std::find(plan.channelsHz.begin(), end, frequency) != end) {
            throw std::invalid_argument("Invalid ACARS channel");
        }
    }
    return plan;
}

uint32_t checkedQueueSize(uint32_t count) {
    if (!count || count > IqPool::Config::kMaxSlots) {
        throw std::invalid_argument("Invalid ACARS PCM queue size");
    }
    return count;
}

bool accepts(const AcarsPoolPlan& plan, const BlockMeta& meta) {
    if (!input_rates::acarsRate(meta.sampleRate) || meta.count > input_rates::blockLimit(meta.sampleRate)) return false;
    if (meta.centerHz < 117000000 || meta.centerHz > 138000000) return false;
    if (!meta.count || meta.count > kMaxIqComplex ||
        meta.first > uint64_t(std::numeric_limits<int64_t>::max()) / 2 - meta.count)
        return false;
    for (uint32_t c = 0; c < plan.count; ++c) {
        const auto offset = std::abs(plan.channelsHz[c] - meta.centerHz);
        if (offset < 20000 || offset > meta.sampleRate / 2 - 32000) return false;
    }
    return true;
}
}

struct AcarsPoolConsumer::Impl {
    const AcarsPoolPlan plan;
    const uint32_t queueBlocks;
    std::unique_ptr<AcarsPoolPcm[]> queue;
    acars_detail::ChannelBank bank;
    consumer_detail::Continuity continuity;
    OutputSignal outputSignal;
    bool needReset = true;
    uint64_t origin = 0, nextPcm = 0;

    std::atomic<bool> retired{false};
    std::atomic<uint64_t> readPosition{0}, writePosition{0};
    std::atomic<uint64_t> progressSequence{0}, sourceThrough{0};
    std::atomic<uint32_t> sourceGeneration{0};
    std::atomic<uint64_t> published{0}, pcm{0}, dropped{0}, droppedComplex{0}, stale{0}, rejected{0};

    Impl(AcarsPoolPlan config, uint32_t blocks, uint32_t rate)
        : plan(checkedPlan(std::move(config))), queueBlocks(checkedQueueSize(blocks)),
          queue(new AcarsPoolPcm[queueBlocks]), bank(rate) {}

    void consume(const cf32* samples, const BlockMeta& meta);

    void resetAtNextBlock() {
        if (!needReset) continuity.advance();
        needReset = true;
    }
};

AcarsPoolConsumer::AcarsPoolConsumer(AcarsPoolPlan plan, uint32_t queueBlocks, uint32_t rate)
    : impl_(std::make_unique<Impl>(std::move(plan), queueBlocks, rate)) {}

AcarsPoolConsumer::~AcarsPoolConsumer() = default;

ConsumerSpec AcarsPoolConsumer::spec() const { return {}; }
const AcarsPoolPlan& AcarsPoolConsumer::plan() const { return impl_->plan; }

void AcarsPoolConsumer::gap(const IqGap& gap) {
    impl_->continuity.gap(gap);
    impl_->needReset = true;
}

void AcarsPoolConsumer::reconfigure(const BlockMeta& meta) {
    impl_->continuity.reconfigure(meta);
    impl_->needReset = true;
}

void AcarsPoolConsumer::process(const cf32* samples, const BlockMeta& meta) {
    auto& s = *impl_;
    if (s.retired.load(std::memory_order_acquire)) return;
    s.consume(samples, meta);
    // Single writer, SC snapshots: an even sequence brackets a coherent pair.
    s.progressSequence.fetch_add(1);
    s.sourceGeneration.store(meta.generation);
    s.sourceThrough.store(meta.first + meta.count);
    s.progressSequence.fetch_add(1);
    s.outputSignal.notify();
}

void AcarsPoolConsumer::Impl::consume(const cf32* samples, const BlockMeta& meta) {
    auto& s = *this;
    if (!accepts(s.plan, meta)) {
        s.rejected.fetch_add(1, std::memory_order_relaxed);
        s.resetAtNextBlock();
        return;
    }

    const auto position = s.writePosition.load(std::memory_order_relaxed);
    if (position - s.readPosition.load(std::memory_order_acquire) == s.queueBlocks) {
        s.dropped.fetch_add(1, std::memory_order_relaxed);
        s.droppedComplex.fetch_add(meta.count, std::memory_order_relaxed);
        s.resetAtNextBlock();
        return;
    }
    if (s.needReset) {
        s.bank.reset(meta.sampleRate, meta.centerHz, s.plan.channelsHz.data(), s.plan.count);
        s.origin = meta.first;
        s.nextPcm = 0;
        s.needReset = false;
    }

    auto& batch = s.queue[position % s.queueBlocks];
    for (uint32_t c = 0; c < s.plan.count; ++c) {
        // Every channel has the same rate and decimation phase.
        batch.count = s.bank.process(c, samples, meta.count, batch.channels[c].data());
    }
    if (!batch.count) return;

    batch.boundary = s.continuity.stamp();
    batch.input = meta;
    batch.origin = s.origin;
    batch.firstPcm = s.nextPcm;
    s.nextPcm += batch.count;
    s.writePosition.store(position + 1, std::memory_order_release);
    s.continuity.published();
    s.published.fetch_add(1, std::memory_order_relaxed);
    s.pcm.fetch_add(batch.count, std::memory_order_relaxed);
}

bool AcarsPoolConsumer::isCurrent(uint64_t epoch) const {
    const auto& s = *impl_;
    return epoch != 0 && !s.retired.load(std::memory_order_acquire) &&
           epoch == s.continuity.epoch();
}

bool AcarsPoolConsumer::read(AcarsPoolPcm& out) {
    auto& s = *impl_;
    auto position = s.readPosition.load(std::memory_order_relaxed);
    const auto end = s.writePosition.load(std::memory_order_acquire);
    while (position != end) {
        const auto& batch = s.queue[position % s.queueBlocks];
        const auto epoch = batch.boundary.epoch;
        if (isCurrent(epoch)) {
            out.boundary = batch.boundary;
            out.input = batch.input;
            out.origin = batch.origin;
            out.firstPcm = batch.firstPcm;
            out.count = batch.count;
            for (uint32_t c = 0; c < s.plan.count; ++c) {
                std::copy_n(batch.channels[c].data(), batch.count, out.channels[c].data());
            }
        } else {
            s.readPosition.store(++position, std::memory_order_release);
            s.stale.fetch_add(1, std::memory_order_relaxed);
            continue;
        }
        s.readPosition.store(++position, std::memory_order_release);
        if (isCurrent(epoch)) return true;
        s.stale.fetch_add(1, std::memory_order_relaxed);
    }
    return false;
}

OutputSignal& AcarsPoolConsumer::outputSignal() { return impl_->outputSignal; }

void AcarsPoolConsumer::retire() {
    impl_->retired.store(true, std::memory_order_release);
    impl_->outputSignal.notify();
}

std::optional<AcarsPoolProgress> AcarsPoolConsumer::progress() const {
    const auto& s = *impl_;
    const auto first = s.progressSequence.load();
    if (!first || first % 2) return {};
    const AcarsPoolProgress progress{s.sourceGeneration.load(), s.sourceThrough.load()};
    if (s.progressSequence.load() != first) return {};
    return progress;
}

AcarsPoolStats AcarsPoolConsumer::stats() const {
    const auto& s = *impl_;
    return {s.published.load(std::memory_order_relaxed), s.pcm.load(std::memory_order_relaxed),
            s.dropped.load(std::memory_order_relaxed), s.droppedComplex.load(std::memory_order_relaxed),
            s.stale.load(std::memory_order_relaxed), s.rejected.load(std::memory_order_relaxed),
            s.continuity.skipped(), s.continuity.gaps(), s.continuity.unlocated()};
}

}  // namespace sdr
