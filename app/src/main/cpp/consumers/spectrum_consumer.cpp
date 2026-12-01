#include "spectrum_consumer.h"

#include <mutex>

namespace sdr {
namespace {
constexpr uint32_t kWindows = 8;
constexpr uint32_t kFramesPerSecond = 20;
}

struct SpectrumConsumer::Impl {
    const SpectrumPlan& plan = spectrumPlan();
    std::array<cf32, FFT_SIZE> window{};
    std::array<std::complex<double>, FFT_SIZE> scratch{};
    std::array<double, FFT_SIZE> power{};
    uint32_t fill = 0, averaged = 0, throttle = 0, throttleAfterFrame = 0;
    uint64_t sequence = 0;
    consumer_detail::Continuity continuity;
    mutable std::mutex latestMutex;
    SpectrumFrame latest;
    std::atomic<uint64_t> computed{0}, throttled{0}, published{0}, busy{0};

    void reset() {
        fill = averaged = throttle = 0;
        power.fill(0);
    }

    void finishWindow(const BlockMeta& meta, uint64_t end) {
        if (throttle) {
            --throttle;
            throttled.fetch_add(1, std::memory_order_relaxed);
            return;
        }
        spectrumWindowPower([this](int i) { return std::complex<double>(window[i]); },
                            scratch, power, plan);
        computed.fetch_add(1, std::memory_order_relaxed);
        if (++averaged != kWindows) return;

        {
            std::unique_lock lock(latestMutex, std::try_to_lock);
            if (lock.owns_lock()) {
                latest.sequence = ++sequence;
                latest.generation = meta.generation;
                latest.centerHz = meta.centerHz;
                latest.sampleRate = meta.sampleRate;
                latest.source = {end - FFT_SIZE - (kWindows - 1) * FFT_HOP, end};
                latest.boundary = continuity.stamp();
                latest.windows = kWindows;
                latest.effectiveAverages = double(kWindows) * kWindows /
                    (kWindows + 2 * (kWindows - 1) * plan.overlapPower[FFT_HOP]);
                spectrumPowerToDb(power, kWindows, plan, latest.dbfs.data());
                continuity.published();
                published.fetch_add(1, std::memory_order_relaxed);
            } else {
                busy.fetch_add(1, std::memory_order_relaxed);
            }
        }
        averaged = 0;
        power.fill(0);
        throttle = throttleAfterFrame;
    }
};

SpectrumConsumer::SpectrumConsumer() : impl_(std::make_unique<Impl>()) {}
SpectrumConsumer::~SpectrumConsumer() = default;
ConsumerSpec SpectrumConsumer::spec() const { return {}; }

void SpectrumConsumer::gap(const IqGap& gap) {
    impl_->continuity.gap(gap);
    impl_->reset();
}

void SpectrumConsumer::reconfigure(const BlockMeta& meta) {
    impl_->continuity.reconfigure(meta);
    impl_->reset();
    constexpr uint32_t spanPerSecond = kFramesPerSecond * FFT_HOP;
    const auto hops = (uint64_t(meta.sampleRate) + spanPerSecond - 1) / spanPerSecond;
    impl_->throttleAfterFrame = hops > kWindows ? uint32_t(hops - kWindows) : 0;
}

void SpectrumConsumer::process(const cf32* samples, const BlockMeta& meta) {
    auto& state = *impl_;
    uint32_t consumed = 0;
    while (consumed < meta.count) {
        const auto take = std::min(meta.count - consumed, FFT_SIZE - state.fill);
        std::copy_n(samples + consumed, take, state.window.begin() + state.fill);
        state.fill += take;
        consumed += take;
        if (state.fill != FFT_SIZE) continue;
        state.finishWindow(meta, meta.first + consumed);
        std::copy_n(state.window.begin() + FFT_HOP, FFT_HOP, state.window.begin());
        state.fill = FFT_HOP;
    }
}

bool SpectrumConsumer::readLatest(uint32_t generation, uint64_t afterSequence, SpectrumFrame& out) const {
    auto& state = *impl_;
    std::unique_lock lock(state.latestMutex, std::try_to_lock);
    if (!lock.owns_lock()) return false;
    const auto& frame = state.latest;
    if (frame.sequence <= afterSequence || frame.generation != generation ||
        frame.boundary.epoch != state.continuity.epoch()) return false;
    // Gap/reconfigure share the worker with publication, but do not take this
    // lock. Check again after copying to reject a concurrent invalidation.
    SpectrumFrame copy = frame;
    if (copy.boundary.epoch != state.continuity.epoch()) return false;
    out = copy;
    return true;
}

uint64_t SpectrumConsumer::epoch() const { return impl_->continuity.epoch(); }

SpectrumConsumerStats SpectrumConsumer::stats() const {
    const auto& s = *impl_;
    return {s.computed.load(), s.throttled.load(), s.published.load(), s.busy.load(),
            s.continuity.skipped(), s.continuity.gaps(), s.continuity.unlocated()};
}

}  // namespace sdr
