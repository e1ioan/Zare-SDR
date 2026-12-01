#include "consumers/acars_consumer.h"
#include "../iq_pool/test_support.h"

using namespace test;

#ifdef WP2_ALLOCATIONS
void startAllocationProbe();
uint64_t stopAllocationProbe();
#endif

namespace {
constexpr uint32_t block = 4096;
constexpr int64_t center = 131625000;
constexpr uint32_t rate = 1024000;

AcarsPoolPlan europe() {
    return {"eu-acars", {131725000, 131525000, 131825000, 131850000}, 4};
}

struct Feed {
    std::array<uint8_t, 2 * block> samples{};
    uint64_t pushes = 0;
    IqPool::Handle handle;

    explicit Feed(IqPool::Handle attached) : handle(attached) {
        samples.fill(128);
    }

    void send(IqPool& pool, uint64_t first, uint32_t generation = 1,
              bool gap = false, int64_t rf = center, uint32_t sampleRate = rate,
              uint32_t count = block) {
        CHECK(pool.pushCu8(samples.data(), 2 * count, count,
              {first, sampleRate, rf, generation, gap}) == Push::Published);
        ++pushes;
    }

    void wait(IqPool& pool, uint64_t expected) const {
        waitFor([&] {
            const auto stats = pool.consumerStats(handle);
            return stats && stats->blocks == expected;
        });
    }

    void drain(IqPool& pool) const { wait(pool, pushes); }
};

void lifecycle() {
    IqPool pool({8, block, 1, 5});
    auto consumer = std::make_shared<AcarsPoolConsumer>(europe(), 2);
    Feed feed(attach(pool, consumer));
    AcarsPoolPcm pcm;
    CHECK(!consumer->read(pcm) && !consumer->progress());
    feed.send(pool, 11);
    feed.drain(pool);
    CHECK(consumer->read(pcm));
    CHECK(pcm.origin == 11 && pcm.firstPcm == 0 && pcm.count == block / 16);
    const auto initial = pcm.boundary.epoch;
    CHECK(consumer->isCurrent(initial));

    // Fill the two result slots, then prove bounded loss and full modem reset.
    for (int i = 1; i <= 3; ++i) {
        feed.send(pool, 11 + i * block);
        feed.drain(pool);
    }
    CHECK(!consumer->isCurrent(initial) && !consumer->read(pcm));
    auto stats = consumer->stats();
    CHECK(stats.outputDroppedBlocks == 1 && stats.outputDroppedComplex == block &&
          stats.staleBatches == 2 && stats.poolSkippedBlocks == 0);
    feed.send(pool, 11 + 4 * block);
    feed.drain(pool);
    CHECK(consumer->read(pcm));
    CHECK(pcm.origin == 11 + 4 * block && pcm.firstPcm == 0);

    // Explicit unknown gap on an otherwise contiguous source clock.
    feed.send(pool, 11 + 5 * block, 1, true);
    feed.drain(pool);
    CHECK(consumer->read(pcm));
    CHECK(pcm.boundary.gap && pcm.boundary.gap->unlocated && pcm.firstPcm == 0);
    CHECK(pcm.origin == 11 + 5 * block);

    // Retune to a center where a plan channel lands at DC. Reject it, then
    // recover on a new, compatible generation with the 2 MHz clock.
    const auto beforeRetune = pcm.boundary.epoch;
    feed.send(pool, 11 + 6 * block, 2, false, 131725000);
    feed.drain(pool);
    CHECK(!consumer->isCurrent(beforeRetune) && !consumer->read(pcm));
    CHECK(consumer->stats().rejectedInputBlocks == 1);
    feed.send(pool, 0, 3, false, center + 5000, 2000000);
    feed.drain(pool);
    CHECK(consumer->read(pcm));
    CHECK(pcm.firstPcm == 0 && pcm.input.sampleRate == 2000000 && pcm.count == 131);
    CHECK(pcm.origin == 0 && pcm.input.generation == 3);
    const auto beforeStop = pcm.boundary.epoch;
    feed.send(pool, block, 3, false, center + 5000, 2000000);
    feed.drain(pool);
    const auto progress = consumer->progress();
    CHECK(progress && progress->generation == 3 && progress->sourceThrough == 2 * block);
    consumer->retire();
    CHECK(!consumer->isCurrent(beforeStop) && !consumer->read(pcm));
    CHECK(pool.detach(feed.handle, 5s) == Completion::Complete);
    stats = consumer->stats();
    CHECK(stats.staleBatches == 3 && stats.gaps == 1 && stats.unlocatedGaps == 1);
    std::printf("PASS lifecycle: output drops=%lu stale=%lu rejected=%lu explicit gaps=%lu\n",
        (unsigned long)stats.outputDroppedBlocks, (unsigned long)stats.staleBatches,
        (unsigned long)stats.rejectedInputBlocks, (unsigned long)stats.gaps);
}

struct HeldConsumer : IqConsumer {
    std::shared_ptr<AcarsPoolConsumer> target;
    std::atomic<bool> entered{false}, release{false};
    explicit HeldConsumer(std::shared_ptr<AcarsPoolConsumer> inner) : target(std::move(inner)) {}
    ConsumerSpec spec() const override { return target->spec(); }
    void process(const cf32* samples, const BlockMeta& meta) override {
        if (!entered.exchange(true)) waitFor([&] { return release.load(); });
        target->process(samples, meta);
    }
    void gap(const IqGap& g) override { target->gap(g); }
    void reconfigure(const BlockMeta& m) override { target->reconfigure(m); }
};

void laggingWorker() {
    IqPool pool({4, block, 1, 1});
    auto acars = std::make_shared<AcarsPoolConsumer>(europe(), 2);
    auto held = std::make_shared<HeldConsumer>(acars);
    Feed feed(attach(pool, held));
    feed.send(pool, 0);
    waitFor([&] { return held->entered.load(); });
    for (int i = 1; i < 40; ++i) feed.send(pool, i * block);
    held->release.store(true);
    feed.wait(pool, 2);
    AcarsPoolPcm pcm;
    CHECK(acars->read(pcm));
    CHECK(pcm.origin == 39 * block && pcm.firstPcm == 0);
    CHECK(pcm.boundary.gap && pcm.boundary.gap->missing);
    CHECK(pcm.boundary.gap->missing->first == block);
    CHECK(pcm.boundary.gap->missing->end == 39 * block);
    const auto stats = acars->stats();
    CHECK(stats.poolSkippedBlocks == 38 && stats.staleBatches == 1 &&
          stats.outputDroppedBlocks == 0);
    CHECK(pool.detach(feed.handle, 5s) == Completion::Complete);
    std::puts("PASS lag: 38 pool skips, one stale batch, zero ACARS output drops");
}

void steady() {
    for (uint32_t sampleRate : {1024000u, 2000000u, 2048000u, 5120000u}) {
        IqPool pool({8, block, 1, 5});
        auto acars = std::make_shared<AcarsPoolConsumer>(europe(), 4);
        Feed feed(attach(pool, acars));
        AcarsPoolPcm pcm;
        feed.send(pool, 0, 1, false, center, sampleRate);
        feed.drain(pool);
        CHECK(acars->read(pcm));
        uint64_t totalPcm = pcm.count;
#ifdef WP2_ALLOCATIONS
        startAllocationProbe();
#endif
        for (uint32_t i = 1; i <= 300; ++i) {
            feed.send(pool, i * block, 1, false, center, sampleRate);
            feed.drain(pool);
            CHECK(acars->read(pcm) && pcm.firstPcm == totalPcm);
            totalPcm += pcm.count;
        }
#ifdef WP2_ALLOCATIONS
        const auto calls = stopAllocationProbe();
        CHECK(calls == 0);
        std::printf("PASS native allocation probe at %u: %lu calls\n", sampleRate,
            (unsigned long)calls);
#endif
        const auto stats = acars->stats();
        CHECK(totalPcm == (301ULL * block * 64000) / sampleRate);
        CHECK(stats.publishedBatches == 301 && stats.outputDroppedBlocks == 0 &&
              stats.poolSkippedBlocks == 0 && stats.staleBatches == 0);
        CHECK(pool.detach(feed.handle, 5s) == Completion::Complete);
    }
    std::puts("PASS paced native input blocks at all four rates");
}
}

void channelBank5120() {
    using namespace sdr::acars_detail;
    Channel channel;
    // Inspect the migrated cascade with the actual production channel FIR.
    auto spec = rate_conversion::blackman(128000, 64000, 129, 6500);
    spec.order = rate_conversion::Order::NewestFirst;
    spec.sinc = rate_conversion::Sinc::NormalizedCutoff;
    const rate_conversion::Plan<double> plan(spec);
    channel.reset(5120000, 0, plan);
    std::array<std::complex<double>, 16384> samples;
    samples.fill({1, -1});
    std::array<float, kMaxPcm> output{};
    uint64_t inputCount = 0, outputCount = 0;
    for (int n = 0; n < 100; ++n) {
        const uint32_t count = n % 2 ? 4032 : 16384;
        const auto produced = channel.process(samples.data(), count, plan, output.data());
        inputCount += count;
        outputCount += produced;
        CHECK(outputCount == inputCount / 80);
        CHECK(channel.coarse.position() == uint32_t(inputCount % 40));
        for (uint32_t k = 0; k < produced; ++k) CHECK(std::isfinite(output[k]));
        CHECK(std::abs(channel.coarse.sums()[0][0] - 40) < 1e-10);
        CHECK(std::abs(channel.coarse.sums()[0][1] + 40) < 1e-10);
    }
    CHECK(std::abs(channel.coarse.sums()[1][0] - 40) < 1e-10);
    CHECK(std::abs(channel.coarse.sums()[1][1] + 40) < 1e-10);
    CHECK(std::abs(channel.coarse.sums()[2][0] - 40) < 1e-10);
    CHECK(std::abs(channel.coarse.sums()[2][1] + 40) < 1e-10);
    AcarsPoolConsumer consumer(europe(), 2);
    std::array<cf32, 4032> input{};
    BlockMeta meta{};
    meta.first = 73;
    meta.count = input.size();
    meta.sampleRate = 5120000;
    meta.centerHz = 131725000; // exactly on one channel, invalid DC placement
    consumer.reconfigure(meta);
    consumer.process(input.data(), meta);
    CHECK(consumer.stats().rejectedInputBlocks == 1);
    AcarsPoolPcm batch;
    CHECK(!consumer.read(batch));
    meta.centerHz = center;
    consumer.reconfigure(meta);
    consumer.process(input.data(), meta);
    CHECK(consumer.read(batch) && batch.count == input.size() / 80);
    CHECK(batch.origin == meta.first && batch.firstPcm == 0);
    std::puts("PASS factor-40 full-scale numeric bounds and block-independent output schedule");
}

int main() {
    lifecycle();
    laggingWorker();
    steady();
    channelBank5120();
}
