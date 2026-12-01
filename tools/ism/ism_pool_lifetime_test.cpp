// SPDX-License-Identifier: GPL-3.0-or-later
#include "consumers/ism_pool_consumer.h"
#include "test_support.h"

namespace {
using namespace test;
constexpr uint32_t rate = 1024000;
constexpr int64_t center = 433920000;
constexpr uint32_t width = 128;

void feed(IqPool& pool, uint64_t first, uint32_t gen = 0, int64_t hz = center) {
    std::array<uint8_t, width * 2> bytes{};
    for (uint32_t i = 0; i < width; ++i) {
        bytes[2 * i] = (first + i) % 253;
        bytes[2 * i + 1] = 127;
    }
    CHECK(pool.pushCu8(bytes.data(), bytes.size(), width, {first, rate, hz, gen}) == Push::Published);
}

void waitThrough(const IsmPoolConsumer& consumer, uint32_t gen, uint64_t through) {
    waitFor([&] {
        const auto p = consumer.progress();
        return p && p->generation == gen && p->through == through;
    });
}

void boundedOutput() {
    IqPool pool;
    auto ism = std::make_shared<IsmPoolConsumer>(rate, center, 2);
    const auto id = attach(pool, ism);
    for (uint64_t n = 0; n < 3; ++n) {
        feed(pool, n * width);
        waitThrough(*ism, 0, (n + 1) * width);
    }
    CHECK(ism->stats().overflowBlocks == 1 && ism->stats().overflowComplex == width);
    IsmPoolBatch batch;
    CHECK(!ism->read(batch));
    CHECK(ism->stats().staleBlocks == 2 && ism->stats().staleComplex == 2 * width);
    feed(pool, 3 * width);
    waitThrough(*ism, 0, 4 * width);
    CHECK(ism->read(batch) && batch.input.first == 3 * width && ism->current(batch.epoch));
    CHECK(batch.fsk.channels == 1 && batch.fsk.firstOffset == 1 &&
          batch.fsk.stride == 2 && batch.fsk.count == width / 2);
    // Verify sparse offsets on the new grid after overflow.
    for (int i = 0; i < batch.pulses.count; ++i)
        CHECK(batch.pulses.offsetsComplex[i] % 4 == 3);
    const auto copied = batch.epoch;
    feed(pool, 0, 1, center + 10000);
    waitThrough(*ism, 1, width);
    CHECK(!ism->current(copied) && !ism->read(batch) && ism->stats().rejectedBlocks == 1);
    feed(pool, 0, 2);
    waitThrough(*ism, 2, width);
    CHECK(ism->read(batch) && batch.input.generation == 2 && batch.input.centerHz == center);
    CHECK(pool.detach(id, 1s) == Completion::Complete);
    CHECK(ism->current(batch.epoch)); // EOF may drain a detached binding.
    ism->retire();
    CHECK(!ism->current(batch.epoch));
    CHECK(pool.producerStats()->droppedIncomingBlocks == 0);
    std::puts("PASS bounded ring: one overflow, two stale batches, exact reset grid, retune and EOF");
}

void bandRetune() {
    constexpr int64_t highBand = 868300000;
    CHECK(sdr::ism_detail::acceptsPool(rate, highBand));
    CHECK(sdr::ism_detail::acceptsPool(2000000, 863000000));
    CHECK(sdr::ism_detail::acceptsPool(rate, 870000000));
    CHECK(!sdr::ism_detail::acceptsPool(rate, 862999999));
    CHECK(!sdr::ism_detail::acceptsPool(rate, 870000001));
    CHECK(sdr::ism_detail::acceptsPool(5120000, highBand));
    CHECK(!sdr::ism_detail::acceptsPool(250000, highBand));
    IqPool pool;
    auto ism = std::make_shared<IsmPoolConsumer>(rate, highBand, 2);
    const auto id = attach(pool, ism);
    IsmPoolBatch batch;
    feed(pool, 0, 0, highBand);
    waitThrough(*ism, 0, width);
    CHECK(ism->read(batch) && batch.input.centerHz == highBand && ism->current(batch.epoch));
    const auto oldEpoch = batch.epoch;
    feed(pool, 0, 1, center);
    waitThrough(*ism, 1, width);
    CHECK(!ism->current(oldEpoch) && !ism->read(batch) && ism->stats().rejectedBlocks == 1);
    feed(pool, 0, 2, highBand);
    waitThrough(*ism, 2, width);
    CHECK(ism->read(batch) && batch.input.generation == 2 && batch.input.centerHz == highBand);
    CHECK(pool.detach(id, 1s) == Completion::Complete && ism->current(batch.epoch));
    ism->retire();
    CHECK(!ism->current(batch.epoch));
    std::puts("PASS 868 band admission, wrong-band invalidation, fresh generation and EOF");
}

void fskGrid() {
    using namespace sdr::ism_detail;
    FskBank bank(2000000, 868300000, 1536000);
    FskBatch batch;
    int first = 0;
    for (int n : {1, 2, 257, 4031, 16384, 3}) {
        bank.begin(batch);
        for (int i = 0; i < n; ++i) bank.push({0.016f, 0.065f}, i, batch);
        CHECK(batch.channels == 1 && batch.centers[0] == 868300000 &&
              batch.centers[1] == 0 && batch.stride == 4);
        CHECK(batch.count == (first + n) / 4 - first / 4);
        CHECK(batch.firstOffset == (batch.count ? 3 - first % 4 : 0));
        for (int c = 0; c < batch.channels; ++c)
            for (int i = 0; i < batch.count; ++i) CHECK(batch.values[c][i] == kFskIdle);
        first += n;
    }
    bank.reset();
    bank.begin(batch);
    for (int i = 0; i < 4; ++i) bank.push({}, i, batch);
    CHECK(batch.count == 1 && batch.firstOffset == 3);
    FskBank narrower(2000000, 868300000, 1400000);
    narrower.begin(batch);
    CHECK(batch.channels == 1);
    FskBank lowRate(1024000, 868300000, 1024000);
    lowRate.begin(batch);
    CHECK(batch.channels == 1 && batch.stride == 2);
    FskBank manual(2048000, 868950000, 2048000);
    manual.begin(batch);
    CHECK(batch.channels == 1 && batch.centers[0] == 868950000 && batch.centers[1] == 0);
    std::puts("PASS FSK exact split/reset grid, DC idle, tuned channel only at all rates");
}

struct SlowIsm : IqConsumer {
    IsmPoolConsumer ism{rate, center, 4};
    std::atomic<bool> hold{true}, entered{false};

    ConsumerSpec spec() const override { return ism.spec(); }
    void gap(const IqGap& gap) override { ism.gap(gap); }
    void reconfigure(const BlockMeta& meta) override { ism.reconfigure(meta); }
    void process(const cf32* samples, const BlockMeta& meta) override {
        if (hold.load()) {
            const auto saved = meta;
            const auto sample = samples[0];
            entered.store(true);
            waitFor([&] { return !hold.load(); });
            CHECK(meta.first == saved.first && meta.generation == saved.generation);
            CHECK(meta.centerHz == saved.centerHz && samples[0] == sample);
        }
        ism.process(samples, meta);
    }
};

void slowIsolation() {
    IqPool pool;
    auto slow = std::make_shared<SlowIsm>();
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
    waitThrough(slow->ism, 1, 40 * width);
    CHECK(pool.stop(1s) == Completion::Complete);
    CHECK(pool.producerStats()->droppedIncomingBlocks == 0);
    CHECK(pool.consumerStats(fastId)->skippedBlocks == 0);
    const auto skipped = pool.consumerStats(slowId)->skippedBlocks;
    CHECK(skipped == 38 && slow->ism.stats().poolSkippedBlocks == skipped);
    CHECK(slow->ism.stats().unlocated == 1);
    IsmPoolBatch batch;
    CHECK(slow->ism.read(batch) && batch.input.generation == 1 && batch.input.first == 39 * width);
    CHECK(!slow->ism.read(batch) && slow->ism.stats().staleBlocks == 1);
    std::printf("PASS slow ISM isolation: producer drops=0, peer skips=0, ISM skips=%llu\n",
                static_cast<unsigned long long>(skipped));
}

void retireWhileLeased(bool stop) {
    IqPool pool;
    auto slow = std::make_shared<SlowIsm>();
    const auto id = attach(pool, slow);
    feed(pool, 0);
    waitFor([&] { return slow->entered.load(); });
    slow->ism.retire();
    const auto result = stop ? pool.stop(1ms) : pool.detach(id, 1ms);
    CHECK(result == Completion::TimedOut);
    slow->hold.store(false);
    const auto final = stop ? pool.stop(1s) : pool.detach(id, 1s);
    CHECK(final == Completion::Complete);
    IsmPoolBatch batch;
    CHECK(!slow->ism.read(batch));
    std::printf("PASS retire and %s while an ISM lease is held\n", stop ? "stop" : "detach");
}

void spscRace() {
    IqPool pool({11, width, 2, 8});
    auto ism = std::make_shared<IsmPoolConsumer>(rate, center, 3);
    const auto id = attach(pool, ism);
    std::atomic<bool> done{false};
    std::atomic<uint64_t> copies{0};
    std::thread reader([&] {
        IsmPoolBatch batch;
        while (!done.load()) {
            const auto sequence = ism->outputSignal().sequence();
            if (!ism->read(batch)) {
                ism->outputSignal().wait(sequence, 5);
                continue;
            }
            CHECK(batch.input.count == width && batch.input.centerHz == center);
            const auto& pulses = batch.pulses;
            CHECK(pulses.count >= 0 && pulses.count <= int(width / 4));
            for (int i = 0; i < pulses.count; ++i) {
                const auto offset = pulses.offsetsComplex[i];
                CHECK(offset >= 0 && offset < int(width) && offset % 4 == 3);
                CHECK(pulses.types[i] >= 0 && pulses.types[i] <= 2);
                CHECK(std::isfinite(pulses.highs[i]) && std::isfinite(pulses.gaps[i]));
                CHECK(i == 0 || offset > pulses.offsetsComplex[i - 1]);
            }
            if (++copies % 11 == 0) std::this_thread::sleep_for(100us);
        }
    });
    constexpr uint64_t blocks = 20000;
    for (uint64_t n = 0; n < blocks; ++n) {
        const auto gen = uint32_t(n / 113);
        feed(pool, n * width, gen);
        waitThrough(*ism, gen, (n + 1) * width);
    }
    ism->retire();
    CHECK(pool.detach(id, 1s) == Completion::Complete);
    done.store(true);
    ism->outputSignal().notify();
    reader.join();
    CHECK(copies > 0 && pool.producerStats()->droppedIncomingBlocks == 0);
    std::printf("PASS SPSC/read/epoch/wake race: %llu blocks, %llu copies, %llu ring drops, zero producer drops\n",
                static_cast<unsigned long long>(blocks), static_cast<unsigned long long>(copies.load()),
                static_cast<unsigned long long>(ism->stats().overflowBlocks));
}
}

int main() {
    boundedOutput();
    bandRetune();
    fskGrid();
    slowIsolation();
    retireWhileLeased(false);
    retireWhileLeased(true);
    spscRace();
}
