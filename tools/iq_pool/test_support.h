#pragma once

#include "iq_pool.h"

#include <array>
#include <atomic>
#include <chrono>
#include <cstdio>
#include <cstdlib>
#include <thread>

#define CHECK(expr) do { if (!(expr)) { \
    std::fprintf(stderr, "%s:%d: %s\n", __FILE__, __LINE__, #expr); std::abort(); \
} } while (false)

namespace test {

using namespace std::chrono_literals;
using namespace sdr;
using Push = IqPool::Push;
using Completion = IqPool::Completion;

template <typename Predicate>
void waitFor(Predicate predicate) {
    const auto limit = std::chrono::steady_clock::now() + 20s;
    while (!predicate()) {
        CHECK(std::chrono::steady_clock::now() < limit);
        std::this_thread::sleep_for(50us);
    }
}

inline IqPool::Handle attach(IqPool& pool, const std::shared_ptr<IqConsumer>& consumer) {
    const auto attached = pool.attach(consumer);
    CHECK(attached.status == IqPool::AttachStatus::Attached);
    return attached.handle;
}

inline InputMeta input(uint64_t first, uint32_t generation = 0, bool discontinuity = false) {
    return {first, 2000000, 120910000, generation, discontinuity};
}

inline Push push(IqPool& pool, const InputMeta& meta, uint8_t i = 0, uint8_t q = 255) {
    const uint8_t raw[]{i, q};
    return pool.pushCu8(raw, sizeof(raw), 1, meta);
}

struct Observer : IqConsumer {
    ConsumerSpec spec() const override { return {}; }

    void process(const cf32* samples, const BlockMeta& meta) override {
        if (hold.load()) {
            const auto saved = meta;
            const auto first = samples[0];
            entered.store(true);
            waitFor([&] { return !hold.load(); });
            CHECK(meta.first == saved.first && meta.generation == saved.generation);
            CHECK(meta.sampleRate == saved.sampleRate && meta.centerHz == saved.centerHz);
            CHECK(meta.count == saved.count && meta.sourceFormat == saved.sourceFormat);
            CHECK(meta.discontinuity == saved.discontinuity && meta.clipped == saved.clipped);
            CHECK(samples[0] == first);
        }
        const auto index = count.load(std::memory_order_relaxed);
        CHECK(index < seen.size());
        seen[index] = meta;
        firstSamples[index] = samples[0];
        lastSamples[index] = samples[meta.count - 1];
        count.store(index + 1, std::memory_order_release);
    }

    void gap(const IqGap& gap) override {
        CHECK(gapCount < gaps.size());
        gaps[gapCount++] = gap;
    }

    void reconfigure(const BlockMeta& meta) override {
        CHECK(configCount < configs.size());
        configs[configCount++] = meta;
    }

    std::atomic<bool> hold{false};
    std::atomic<bool> entered{false};
    std::atomic<size_t> count{0};
    std::array<BlockMeta, 80> seen{};
    std::array<cf32, 80> firstSamples{}, lastSamples{};
    std::array<IqGap, 80> gaps{};
    std::array<BlockMeta, 80> configs{};
    size_t gapCount = 0;
    size_t configCount = 0;
};

}  // namespace test
