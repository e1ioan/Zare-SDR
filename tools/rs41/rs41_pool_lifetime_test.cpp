// SPDX-License-Identifier: GPL-3.0-or-later
#include "consumers/rs41_pool_consumer.h"
#include "test_support.h"

namespace {
using namespace test;
constexpr uint32_t rate = 1024000;
constexpr int64_t center = 402000000;
constexpr uint32_t width = 128;

void feed(IqPool& pool, uint64_t first, uint32_t gen = 0, int64_t hz = center) {
    std::array<uint8_t, width * 2> bytes{};
    for (uint32_t i = 0; i < width; ++i) {
        bytes[2 * i] = (first + i) % 253;
        bytes[2 * i + 1] = 127;
    }
    CHECK(pool.pushCu8(bytes.data(), bytes.size(), width, {first, rate, hz, gen}) == Push::Published);
}

void waitThrough(const Rs41PoolConsumer& consumer, uint32_t gen, uint64_t through) {
    waitFor([&] {
        const auto p = consumer.progress();
        return p && p->generation == gen && p->through == through;
    });
}

void boundedOutput() {
    IqPool pool;
    auto rs41 = std::make_shared<Rs41PoolConsumer>(rate, center, 2);
    const auto id = attach(pool, rs41);
    for (uint64_t n = 0; n < 3; ++n) {
        feed(pool, n * width);
        waitThrough(*rs41, 0, (n + 1) * width);
    }
    CHECK(rs41->stats().overflowBlocks == 1 && rs41->stats().overflowComplex == width);
    Rs41PoolBatch batch;
    CHECK(!rs41->read(batch));
    CHECK(rs41->stats().staleBlocks == 2 && rs41->stats().staleComplex == 2 * width);
    feed(pool, 3 * width);
    waitThrough(*rs41, 0, 4 * width);
    CHECK(rs41->read(batch) && batch.input.first == 3 * width && rs41->current(batch.epoch));
    CHECK(batch.discriminatorCount == 7 && batch.offsetsComplex[0] == 31 && batch.offsetsComplex[6] == 127);
    const auto copied = batch.epoch;
    feed(pool, 0, 1, center + 10000);
    waitThrough(*rs41, 1, width);
    CHECK(!rs41->current(copied) && !rs41->read(batch) && rs41->stats().rejectedBlocks == 1);
    feed(pool, 0, 2);
    waitThrough(*rs41, 2, width);
    CHECK(rs41->read(batch) && batch.input.generation == 2 && batch.input.centerHz == center);
    CHECK(pool.detach(id, 1s) == Completion::Complete);
    CHECK(rs41->current(batch.epoch)); // EOF may drain a detached binding.
    rs41->retire();
    CHECK(!rs41->current(batch.epoch));
    CHECK(pool.producerStats()->droppedIncomingBlocks == 0);
    std::puts("PASS bounded ring: one overflow, two stale batches, exact reset grid, retune and EOF");
}

struct SlowRs41 : IqConsumer {
    Rs41PoolConsumer rs41{rate, center, 4};
    std::atomic<bool> hold{true}, entered{false};

    ConsumerSpec spec() const override { return rs41.spec(); }
    void gap(const IqGap& gap) override { rs41.gap(gap); }
    void reconfigure(const BlockMeta& meta) override { rs41.reconfigure(meta); }
    void process(const cf32* samples, const BlockMeta& meta) override {
        if (hold.load()) {
            const auto saved = meta;
            const auto sample = samples[0];
            entered.store(true);
            waitFor([&] { return !hold.load(); });
            CHECK(meta.first == saved.first && meta.generation == saved.generation);
            CHECK(meta.centerHz == saved.centerHz && samples[0] == sample);
        }
        rs41.process(samples, meta);
    }
};

void slowIsolation() {
    IqPool pool;
    auto slow = std::make_shared<SlowRs41>();
    auto fast = std::make_shared<Observer>();
    const auto slowId = attach(pool, slow);
    const auto fastId = attach(pool, fast);
    feed(pool, 0);
    waitFor([&] { return slow->entered.load(); });
    for (uint64_t n = 1; n < 40; ++n) {
        waitFor([&] { return fast->count.load() == n; });
        feed(pool, n * width, n < 20 ? 0 : 1);
    }
    waitFor([&] { return fast->count.load() == 40; });
    slow->hold.store(false);
    waitThrough(slow->rs41, 1, 40 * width);
    CHECK(pool.stop(1s) == Completion::Complete);
    CHECK(pool.producerStats()->droppedIncomingBlocks == 0);
    CHECK(pool.consumerStats(fastId)->skippedBlocks == 0);
    const auto skipped = pool.consumerStats(slowId)->skippedBlocks;
    CHECK(skipped == 38 && slow->rs41.stats().poolSkippedBlocks == skipped);
    CHECK(slow->rs41.stats().unlocated == 1);
    Rs41PoolBatch batch;
    CHECK(slow->rs41.read(batch) && batch.input.generation == 1 && batch.input.first == 39 * width);
    CHECK(!slow->rs41.read(batch) && slow->rs41.stats().staleBlocks == 1);
    std::printf("PASS slow RS41 isolation: producer drops=0, peer skips=0, RS41 skips=%llu\n",
                static_cast<unsigned long long>(skipped));
}

void retireWhileLeased(bool stop) {
    IqPool pool;
    auto slow = std::make_shared<SlowRs41>();
    const auto id = attach(pool, slow);
    feed(pool, 0);
    waitFor([&] { return slow->entered.load(); });
    slow->rs41.retire();
    const auto result = stop ? pool.stop(1ms) : pool.detach(id, 1ms);
    CHECK(result == Completion::TimedOut);
    slow->hold.store(false);
    const auto final = stop ? pool.stop(1s) : pool.detach(id, 1s);
    CHECK(final == Completion::Complete);
    Rs41PoolBatch batch;
    CHECK(!slow->rs41.read(batch));
    std::printf("PASS retire and %s while an RS41 lease is held\n", stop ? "stop" : "detach");
}

void spscRace() {
    IqPool pool({11, width, 2, 8});
    auto rs41 = std::make_shared<Rs41PoolConsumer>(rate, center, 3);
    const auto id = attach(pool, rs41);
    std::atomic<bool> done{false};
    std::atomic<uint64_t> copies{0};
    std::thread reader([&] {
        Rs41PoolBatch batch;
        while (!done.load()) {
            const auto sequence = rs41->outputSignal().sequence();
            if (!rs41->read(batch)) {
                rs41->outputSignal().wait(sequence, 5);
                continue;
            }
            CHECK(batch.input.count == width && batch.input.centerHz == center);
            CHECK(batch.discriminatorCount >= 7 && batch.discriminatorCount <= 8);
            for (int i = 0; i < batch.discriminatorCount; ++i) {
                CHECK(batch.offsetsComplex[i] >= 0 && batch.offsetsComplex[i] < int(width));
                CHECK(std::isfinite(batch.samples[i]) && std::abs(batch.samples[i]) <= 3.14159265358979323846);
            }
            if (++copies % 11 == 0) std::this_thread::sleep_for(100us);
        }
    });
    constexpr uint64_t blocks = 20000;
    for (uint64_t n = 0; n < blocks; ++n) {
        const auto gen = uint32_t(n / 113);
        feed(pool, n * width, gen);
        waitThrough(*rs41, gen, (n + 1) * width);
    }
    rs41->retire();
    CHECK(pool.detach(id, 1s) == Completion::Complete);
    done.store(true);
    rs41->outputSignal().notify();
    reader.join();
    CHECK(copies > 0 && pool.producerStats()->droppedIncomingBlocks == 0);
    std::printf("PASS SPSC/read/epoch/wake race: %llu blocks, %llu copies, %llu ring drops, zero producer drops\n",
                static_cast<unsigned long long>(blocks), static_cast<unsigned long long>(copies.load()),
                static_cast<unsigned long long>(rs41->stats().overflowBlocks));
}
}

int main() {
    boundedOutput();
    slowIsolation();
    retireWhileLeased(false);
    retireWhileLeased(true);
    spscRace();
}
