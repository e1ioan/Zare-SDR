#include "vfo_consumer.h"

#include "../am.h"
#include "../nfm.h"
#include "../wfm.h"
#include "../pool/iq_pool.h"
#include <limits>
#include <mutex>
#include <type_traits>
#include <variant>

namespace sdr {
namespace {
struct Preset { VfoMode mode; uint32_t bandwidthHz; };
constexpr std::array<Preset, 12> kPresets{{
    {VfoMode::Am, 6000}, {VfoMode::Am, 10000}, {VfoMode::Am, 16000},
    {VfoMode::Nfm, 12500}, {VfoMode::Nfm, 25000},
    {VfoMode::Usb, 2400}, {VfoMode::Usb, 2800}, {VfoMode::Usb, 3200},
    {VfoMode::Wfm, 200000},
    {VfoMode::Lsb, 2400}, {VfoMode::Lsb, 2800}, {VfoMode::Lsb, 3200},
}};

auto presetFor(VfoSettings settings) {
    return std::find_if(kPresets.begin(), kPresets.end(), [settings](Preset p) {
        return p.mode == settings.mode && p.bandwidthHz == settings.bandwidthHz;
    });
}

bool valid(VfoSettings settings) {
    const float sq = settings.squelchDbfs;
    return presetFor(settings) != kPresets.end() &&
           std::isfinite(settings.offsetHz) && std::abs(settings.offsetHz) <= input_rates::maximum / 2.0 - 125000 &&
           std::isfinite(sq) && (sq == -120 || (sq >= -100 && sq <= -20));
}

uint32_t checkedQueueSize(uint32_t blocks) {
    if (!blocks || blocks > IqPool::Config::kMaxSlots)
        throw std::invalid_argument("Invalid AM PCM queue size");
    return blocks;
}

struct Config {
    uint32_t generation;
    VfoSettings settings;
    uint64_t revision = 1;
};
}

struct VfoConsumer::Impl {
    using Chain = std::variant<std::monostate, AmDemodulator, NfmDemodulator, WfmDemodulator>;
    const bool amOnly;
    const ConsumerSpec initialSpec;
    std::mutex configMutex;
    Config pending, workerConfig;
    std::array<Chain, kPresets.size()> demods;
    const uint32_t sourceRate;
    uint32_t preparedRate = 0;
    std::optional<rate_conversion::IntegerInterpolator<cf32>> interpolator;
    Chain* active = nullptr;
    bool needReset = true;
    consumer_detail::Continuity continuity;
    OutputSignal outputSignal;
    uint64_t anchor = 0, nextPcm = 0, nextMpx = 0;
    AmPcmBlock scratch;
    VfoMpxBlock mpx;
    const std::unique_ptr<VfoMpxBlock[]> mpxQueue;
    std::atomic<uint64_t> mpxRead{0}, mpxWrite{0}, mpxDropped{0};
    const uint32_t queueBlocks;
    std::unique_ptr<AmPcmBlock[]> queue;
    std::atomic<uint64_t> readPosition{0}, writePosition{0};
    std::atomic<uint64_t> queued{0}, produced{0}, dropped{0}, droppedPcm{0}, stale{0};
    std::atomic<uint64_t> unconfigured{0}, unsupported{0}, outOfSpan{0};

    Impl(int64_t channelHz, uint32_t generation, VfoSettings settings, uint32_t pcmQueueBlocks,
         uint32_t rate, bool amOnly)
        : amOnly(amOnly),
          initialSpec{ConsumerSpec::Kind::Channel, channelHz, float(settings.bandwidthHz), kVfoPcmRate, 0},
          pending{generation, settings}, workerConfig(pending), sourceRate(rate),
          mpxQueue(amOnly ? nullptr : std::make_unique<VfoMpxBlock[]>(checkedQueueSize(pcmQueueBlocks))),
          queueBlocks(checkedQueueSize(pcmQueueBlocks)), queue(std::make_unique<AmPcmBlock[]>(queueBlocks)) {
        if (channelHz <= 0 || !accepts(settings)) throw std::invalid_argument("Invalid VFO consumer settings");
        if (input_rates::vfoClock(rate)) prepareRate(rate);
    }

    void prepareRate(uint32_t input) {
        const auto rate = input_rates::vfoClock(input);
        interpolator.reset();
        if (rate != input) interpolator.emplace(rate / input);
        for (size_t i = 0; i < kPresets.size(); ++i) {
            const auto p = kPresets[i];
            if (amOnly && p.mode != VfoMode::Am) continue;
            auto& chain = demods[i];
            if (p.mode == VfoMode::Wfm) {
                chain.emplace<WfmDemodulator>(rate);
            } else if (p.mode == VfoMode::Nfm) {
                chain.emplace<NfmDemodulator>(rate, p.bandwidthHz, NfmDemodulator::Rates::Native);
            } else {
                const int side = p.mode == VfoMode::Usb ? 1 : (p.mode == VfoMode::Lsb ? -1 : 0);
                chain.emplace<AmDemodulator>(rate, p.bandwidthHz, side, AmDemodulator::Rates::Native);
            }
        }
        active = nullptr;
        needReset = true;
        preparedRate = input;
    }

    bool accepts(VfoSettings settings) const {
        return (!amOnly || settings.mode == VfoMode::Am) && valid(settings);
    }

    void reject(std::atomic<uint64_t>& counter) {
        counter.fetch_add(1, std::memory_order_relaxed);
        if (!needReset) continuity.advance();
        needReset = true;
    }

    bool prepare(const BlockMeta& meta) {
        {
            std::unique_lock lock(configMutex, std::try_to_lock);
            if (lock.owns_lock() && pending.generation == meta.generation) workerConfig = pending;
        }
        if (workerConfig.generation != meta.generation) {
            reject(unconfigured);
            return false;
        }
        if (meta.sampleRate != preparedRate) {
            if ((sourceRate && sourceRate != meta.sampleRate) || !input_rates::vfoClock(meta.sampleRate)) {
                reject(unsupported);
                return false;
            }
            prepareRate(meta.sampleRate);
        }
        if (meta.count > input_rates::blockLimit(meta.sampleRate)) { reject(unsupported); return false; }
        const auto& settings = workerConfig.settings;
        const double guard = settings.mode == VfoMode::Wfm ? 100000.0 : settings.bandwidthHz * .5;
        if (std::abs(settings.offsetHz) > meta.sampleRate / 2.0 - guard) {
            reject(outOfSpan);
            return false;
        }

        auto& chain = demods[presetFor(settings) - kPresets.begin()];
        const bool replaced = active != &chain;
        bool restart = needReset || replaced;
        if (replaced && !needReset) continuity.advance();
        std::visit([&](auto& dsp) {
            using Dsp = std::decay_t<decltype(dsp)>;
            if constexpr (std::is_same_v<Dsp, WfmDemodulator>) {
                if (replaced) dsp.resetMixerPhase();
                if (restart) dsp.discontinuity();
                if (dsp.tune(settings.offsetHz) && !restart) {
                    continuity.advance();
                    restart = true;
                }
            } else if constexpr (!std::is_same_v<Dsp, std::monostate>) {
                if constexpr (std::is_same_v<Dsp, AmDemodulator>) dsp.setAgc(settings.agc);
                dsp.setSquelch(settings.squelchDbfs);
                if (restart) {
                    // Legacy mode/bandwidth dispatch constructs a fresh chain.
                    if (replaced && !amOnly) dsp.resetMixerPhase();
                    dsp.discontinuity();
                    dsp.tune(settings.offsetHz);
                } else {
                    dsp.tuneContinuous(settings.offsetHz);
                }
            }
        }, chain);
        if (restart) {
            if (interpolator) interpolator->reset();
            anchor = meta.first;
            nextPcm = nextMpx = 0;
        }
        active = &chain;
        needReset = false;
        return true;
    }

    void publishMpx(const BlockMeta& meta) {
        if (!mpx.count) return;
        mpx.boundary = continuity.stamp();
        mpx.generation = meta.generation;
        mpx.revision = workerConfig.revision;
        mpx.first = nextMpx;
        nextMpx += mpx.count;
        const auto position = mpxWrite.load(std::memory_order_relaxed);
        if (position - mpxRead.load(std::memory_order_acquire) == queueBlocks) {
            mpxDropped.fetch_add(1, std::memory_order_relaxed);
            return;
        }
        mpxQueue[position % queueBlocks] = mpx;
        mpxWrite.store(position + 1, std::memory_order_release);
        outputSignal.notify();
    }

    void publish() {
        const auto position = writePosition.load(std::memory_order_relaxed);
        if (position - readPosition.load(std::memory_order_acquire) == queueBlocks) {
            dropped.fetch_add(1, std::memory_order_relaxed);
            droppedPcm.fetch_add(scratch.count, std::memory_order_relaxed);
            return;
        }
        queue[position % queueBlocks] = scratch;
        writePosition.store(position + 1, std::memory_order_release);
        continuity.published();
        queued.fetch_add(1, std::memory_order_relaxed);
        outputSignal.notify();
    }
};

VfoConsumer::VfoConsumer(int64_t channelHz, uint32_t generation, VfoSettings settings,
                         uint32_t pcmQueueBlocks, uint32_t sourceRate)
    : VfoConsumer(channelHz, generation, settings, pcmQueueBlocks, sourceRate, false) {}
VfoConsumer::VfoConsumer(int64_t channelHz, uint32_t generation, VfoSettings settings,
                         uint32_t pcmQueueBlocks, uint32_t rate, bool amOnly)
    : impl_(std::make_unique<Impl>(channelHz, generation, settings, pcmQueueBlocks, rate, amOnly)) {}
VfoConsumer::~VfoConsumer() = default;
ConsumerSpec VfoConsumer::spec() const { return impl_->initialSpec; }

uint64_t VfoConsumer::configure(uint32_t generation, VfoSettings settings) {
    auto& s = *impl_;
    if (!s.accepts(settings)) return 0;
    std::lock_guard lock(s.configMutex);
    if (generation < s.pending.generation || s.pending.revision == std::numeric_limits<uint64_t>::max())
        return 0;
    s.pending = {generation, settings, s.pending.revision + 1};
    return s.pending.revision;
}

bool VfoConsumer::trackOffset(uint32_t generation, uint64_t revision, double offsetHz) {
    auto& s = *impl_;
    std::lock_guard lock(s.configMutex);
    auto next = s.pending.settings;
    next.offsetHz = offsetHz;
    if (generation != s.pending.generation || revision != s.pending.revision ||
        next.mode == VfoMode::Wfm || !s.accepts(next)) return false;
    // Only this narrow API keeps the revision and queued fixed-clock PCM.
    s.pending.settings = next;
    return true;
}

void VfoConsumer::gap(const IqGap& gap) {
    impl_->continuity.gap(gap);
    impl_->needReset = true;
    impl_->outputSignal.notify();
}
void VfoConsumer::reconfigure(const BlockMeta& meta) {
    impl_->continuity.reconfigure(meta);
    impl_->needReset = true;
    impl_->outputSignal.notify();
}

void VfoConsumer::process(const cf32* samples, const BlockMeta& meta) {
    auto& s = *impl_;
    if (!s.prepare(meta)) return;

    auto& pcm = s.scratch;
    pcm.count = 0;
    s.mpx.count = 0;
    const auto processSamples = [&](auto emit) {
        if (s.interpolator) {
            for (uint32_t i = 0; i < meta.count; ++i) s.interpolator->push(samples[i], emit);
        } else {
            for (uint32_t i = 0; i < meta.count; ++i) emit(samples[i]);
        }
    };
    std::visit([&](auto& dsp) {
        using Dsp = std::decay_t<decltype(dsp)>;
        if constexpr (std::is_same_v<Dsp, WfmDemodulator>) {
            processSamples([&](cf32 iq) {
                float value, composite;
                bool hasMpx;
                if (dsp.push(iq, value, composite, hasMpx)) {
                    pcm.raw[pcm.count] = pcm.playback[pcm.count] = value;
                    ++pcm.count;
                }
                if (hasMpx) s.mpx.samples[s.mpx.count++] = composite;
            });
            pcm.levelDbfs = dsp.levelDbfs();
            pcm.squelchOpen = true;
            s.publishMpx(meta);
        } else if constexpr (!std::is_same_v<Dsp, std::monostate>) {
            processSamples([&](cf32 iq) {
                float value;
                if (!dsp.push(iq, value)) return;
                pcm.raw[pcm.count] = value;
                pcm.playback[pcm.count] = dsp.playbackSample(value);
                ++pcm.count;
            });
            pcm.levelDbfs = dsp.levelDbfs();
            pcm.squelchOpen = dsp.squelchOpen();
        }
    }, *s.active);
    if (!pcm.count) return;
    pcm.generation = meta.generation;
    pcm.centerHz = meta.centerHz;
    pcm.sourceRate = meta.sampleRate;
    pcm.revision = s.workerConfig.revision;
    pcm.boundary = s.continuity.stamp();
    pcm.sourceAnchor = s.anchor;
    pcm.firstPcm = s.nextPcm;
    pcm.sourceThrough = meta.first + meta.count;
    s.nextPcm += pcm.count;
    s.produced.fetch_add(pcm.count, std::memory_order_relaxed);
    s.publish();
}

bool VfoConsumer::read(uint32_t generation, uint64_t minRevision, AmPcmBlock& out) {
    auto& s = *impl_;
    auto position = s.readPosition.load(std::memory_order_relaxed);
    const auto end = s.writePosition.load(std::memory_order_acquire);
    while (position != end) {
        const auto& slot = s.queue[position % s.queueBlocks];
        // A reader still on an old generation must leave future output queued.
        const auto epoch = s.continuity.epoch();
        if (slot.boundary.epoch == epoch && slot.generation > generation) return false;
        if (slot.boundary.epoch == epoch && slot.generation == generation &&
            slot.revision >= minRevision) {
            AmPcmBlock copy = slot;
            s.readPosition.store(++position, std::memory_order_release);
            if (copy.boundary.epoch == s.continuity.epoch()) {
                out = copy;
                return true;
            }
        } else {
            s.readPosition.store(++position, std::memory_order_release);
        }
        s.stale.fetch_add(1, std::memory_order_relaxed);
    }
    return false;
}

bool VfoConsumer::readMpx(uint32_t generation, uint64_t minRevision, VfoMpxBlock& out) {
    auto& s = *impl_;
    auto position = s.mpxRead.load(std::memory_order_relaxed);
    const auto end = s.mpxWrite.load(std::memory_order_acquire);
    while (position != end) {
        const auto& slot = s.mpxQueue[position % s.queueBlocks];
        const auto epoch = s.continuity.epoch();
        if (slot.boundary.epoch == epoch && slot.generation > generation) return false;
        const bool current = slot.boundary.epoch == epoch && slot.generation == generation &&
                             slot.revision >= minRevision;
        if (current) out = slot;
        s.mpxRead.store(++position, std::memory_order_release);
        if (current && out.boundary.epoch == s.continuity.epoch()) return true;
    }
    return false;
}

uint64_t VfoConsumer::mpxDrops() const { return impl_->mpxDropped.load(std::memory_order_relaxed); }

OutputSignal& VfoConsumer::outputSignal() { return impl_->outputSignal; }

uint64_t VfoConsumer::epoch() const { return impl_->continuity.epoch(); }

AmConsumerStats VfoConsumer::stats() const {
    const auto& s = *impl_;
    return {s.queued.load(), s.produced.load(), s.dropped.load(), s.droppedPcm.load(), s.stale.load(),
            s.unconfigured.load(), s.unsupported.load(), s.outOfSpan.load(), s.continuity.skipped(),
            s.continuity.gaps(), s.continuity.unlocated()};
}

}  // namespace sdr
