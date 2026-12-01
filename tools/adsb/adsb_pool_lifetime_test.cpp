// SPDX-License-Identifier: GPL-3.0-or-later
constexpr unsigned kWideRate = 5120000;
#include "consumers/adsb_pool_consumer.h"
#include "test_support.h"

namespace {
using namespace test;
constexpr uint32_t rate = 2048000;
constexpr int64_t center = 1090000000;
constexpr uint32_t width = 128;

void normalizedCu8() {
    std::array<uint8_t, 512> bytes;
    std::array<cf32, 256> samples;
    for (int i = 0; i < 256; ++i) {
        for (int q = 0; q < 256; ++q) { bytes[2*q] = i; bytes[2*q+1] = q; }
        CHECK(convertCu8(bytes.data(), bytes.size(), 256, samples.data(), samples.size()).valid);
        for (int q = 0; q < 256; ++q) {
            CHECK(samples[q].real() == (float(i)-127.5f)/127.5f);
            CHECK(samples[q].imag() == (float(q)-127.5f)/127.5f);
        }
    }
    std::puts("PASS normalized CU8 conversion: all 65536 I/Q pairs");
}

void feed(IqPool& pool, uint64_t first, uint32_t gen = 0, int64_t hz = center) {
    std::array<uint8_t, width * 2> bytes{};
    for (uint32_t i = 0; i < width; ++i) {
        bytes[2 * i] = (first + i) % 253;
        bytes[2 * i + 1] = 127;
    }
    CHECK(pool.pushCu8(bytes.data(), bytes.size(), width, {first, rate, hz, gen}) == Push::Published);
}

void waitThrough(const AdsbPoolConsumer& consumer, uint32_t gen, uint64_t through) {
    waitFor([&] {
        const auto p = consumer.progress();
        return p && p->generation == gen && p->through == through;
    });
}

void exactCs16() {
    IqPool pool;
    auto adsb = std::make_shared<AdsbPoolConsumer>(rate, center, 2);
    const auto id = attach(pool, adsb);
    // (1,-2) and (2,-2) LSB are distinguishable below one CU8 step.
    const uint8_t samples[] = {1, 0, 254, 255, 2, 0, 254, 255, 255, 127, 0, 128};
    CHECK(pool.pushCs16(samples, sizeof(samples), 3, {0, rate, center, 0}) == Push::Published);
    waitThrough(*adsb, 0, 3);
    AdsbPoolBatch batch;
    CHECK(adsb->read(batch) && batch.input.sourceFormat == IqFormat::CS16_LE);
    double dcI = 0, dcQ = 0;
    const double alpha = 1.0 / (0.005 * rate);
    const int codes[][2] = {{1, -2}, {2, -2}, {32767, -32768}};
    for (int n = 0; n < 3; ++n) {
        const double i = codes[n][0] / 32768.0 - dcI;
        const double q = codes[n][1] / 32768.0 - dcQ;
        CHECK(std::abs(batch.magnitudes[n] - std::hypot(i, q) / std::sqrt(2.0)) < 1e-15);
        dcI += alpha * i;
        dcQ += alpha * q;
    }
    CHECK(pool.detach(id, 1s) == Completion::Complete);
    std::puts("PASS DC-corrected CS16 preserves sub-CU8-LSB differences and rail input");
}

void wideResponse() {
    using namespace adsb_detail;
    constexpr double pi = 3.14159265358979323846;
    const rate_conversion::Plan<float> plan(WideChannel::profile(kWideRate));
    for (unsigned phase = 0; phase < plan.phases(); ++phase) {
        double ripple = 0, alias = -300;
        for (unsigned hz = 0; hz <= kWideRate / 2; hz += 1000) {
            std::complex<double> response{};
            for (unsigned i = 0; i < channelTaps(kWideRate); ++i)
                response += double(plan.coefficients(phase)[i]) * std::polar(1., -2*pi*i*hz/kWideRate);
            const double db = 20 * std::log10(std::max(1e-15, std::abs(response)));
            if (hz <= 780000) ripple = std::max(ripple, std::abs(db));
            if (hz >= kScannerRate / 2) alias = std::max(alias, db);
        }
        CHECK(ripple < 0.07 && alias < -45.);
        std::printf("PASS 97-tap complex FIR phase=%u pass 0..780000 maxAbsDb=%.5f "
                    "stop 1024000..2560000 maxDb=%.5f gridHz=1000\n", phase, ripple, alias);
    }
    // Actual complex input path; envelope-before-FIR would pass this equal-amplitude blocker.
    for (const uint32_t hz : {650000, 1400000}) {
        AdsbPoolConsumer adsb(kWideRate, kCenterHz, 1);
        BlockMeta meta{};
        meta.sampleRate = kWideRate;
        meta.centerHz = kCenterHz;
        meta.count = 4096;
        meta.sourceFormat = IqFormat::CS16_LE;
        std::array<cf32,4096> iq;
        for (unsigned n = 0; n < iq.size(); ++n) iq[n] = std::polar(.5f, float(2*pi*n*hz/kWideRate));
        adsb.reconfigure(meta);
        adsb.process(iq.data(), meta);
        AdsbPoolBatch batch;
        CHECK(adsb.read(batch));
        for (unsigned j = 64; j < batch.scannerCount; ++j) {
            const auto gain = batch.magnitudes[j] / (.5 * kInvSqrt2);
            if (hz == 650000) CHECK(std::abs(gain - 1.) < .001);
            else CHECK(gain < .001);
        }
    }
    std::puts("PASS complex passband tone and out-of-band blocker before envelope");
    // Tiny files and all phases, including empty-output reads and idempotent observed EOF.
    for (unsigned n = 1; n <= 155; ++n) {
        WideChannel channel(kWideRate);
        Magnitude magnitude(kScannerRate);
        std::array<cf32,155> iq{};
        iq.fill({.00001f, -.00002f});
        std::array<double,155> out{};
        const auto live = channel.process(iq.data(), n, magnitude, out.data());
        const auto end = channel.finish(magnitude, out.data() + live);
        CHECK(live + end == (4*n + 8)/10 && end <= 21);
        CHECK(channel.finish(magnitude, out.data()) == 0);
        for (unsigned i = 0; i < live + end; ++i) CHECK(std::isfinite(out[i]) && out[i] > 0);
    }
    std::puts("PASS finite-record 1..155 sample endpoints; zero-output startup, max 21 EOF cells, no second tail");
}

void dcContinuity() {
    const cf32 prefix[] = {{0.25f, -0.5f}, {0.26f, -0.49f}, {0.24f, -0.51f}};
    const cf32 samples[] = {{0.03f, -0.02f}, {0.031f, -0.021f}, {0.032f, -0.018f}};
    BlockMeta meta{};
    meta.sampleRate = rate;
    meta.centerHz = center;
    meta.sourceFormat = IqFormat::CS16_LE;
    meta.count = 3;
    AdsbPoolConsumer fresh(rate, center, 2);
    fresh.reconfigure(meta);
    fresh.process(samples, meta);
    AdsbPoolBatch expected;
    CHECK(fresh.read(expected));
    AdsbPoolConsumer split(rate, center, 2);
    split.reconfigure(meta);
    for (uint32_t n = 0; n < 3; ++n) {
        meta.first = n;
        meta.count = 1;
        split.process(samples + n, meta);
        AdsbPoolBatch actual;
        CHECK(split.read(actual));
        CHECK(actual.magnitudes[0] == expected.magnitudes[n]);
    }
    meta.first = 3;
    meta.count = 3;
    split.process(prefix, meta);
    AdsbPoolBatch discarded;
    CHECK(split.read(discarded));
    IqGap boundary{};
    boundary.unlocated = true;
    split.gap(boundary);
    meta.first = 6;
    split.process(samples, meta);
    AdsbPoolBatch reset;
    CHECK(split.read(reset));
    for (int n = 0; n < 3; ++n) CHECK(reset.magnitudes[n] == expected.magnitudes[n]);
    std::puts("PASS DC estimator is split invariant and resets at a source gap");
}

void unifiedFormats() {
    const cf32 samples[] = {{0.03f, -0.02f}, {0.3f, 0.1f}, {0.031f, -0.019f}, {-0.7f, 0.6f}};
    AdsbPoolBatch expected;
    for (const auto format : {IqFormat::CU8, IqFormat::CS16_LE, IqFormat::CF32_LE}) {
        AdsbPoolConsumer consumer(rate, center, 2);
        BlockMeta meta{};
        meta.sampleRate = rate;
        meta.centerHz = center;
        meta.count = 4;
        meta.sourceFormat = format;
        consumer.reconfigure(meta);
        consumer.process(samples, meta);
        AdsbPoolBatch actual;
        CHECK(consumer.read(actual));
        if (format == IqFormat::CU8) expected = actual;
        for (int n = 0; n < 4; ++n) CHECK(actual.magnitudes[n] == expected.magnitudes[n]);
    }
    std::puts("PASS all source format tags use bit-identical normalized DC and magnitude DSP");
}

void boundedOutput() {
    IqPool pool;
    auto adsb = std::make_shared<AdsbPoolConsumer>(rate, center, 2);
    const auto id = attach(pool, adsb);
    for (uint64_t n = 0; n < 3; ++n) {
        feed(pool, n * width);
        waitThrough(*adsb, 0, (n + 1) * width);
    }
    CHECK(adsb->stats().overflowBlocks == 1 && adsb->stats().overflowComplex == width);
    AdsbPoolBatch batch;
    CHECK(!adsb->read(batch));
    CHECK(adsb->stats().staleBlocks == 2 && adsb->stats().staleComplex == 2 * width);
    feed(pool, 3 * width);
    waitThrough(*adsb, 0, 4 * width);
    CHECK(adsb->read(batch) && batch.input.first == 3 * width && adsb->current(batch.epoch));
    const cf32 firstSample{iq_detail::kCu8Levels[(3 * width) % 253], iq_detail::kCu8Levels[127]};
    CHECK(batch.magnitudes[0] == adsb_detail::normalizedMagnitude(firstSample));
    const auto copied = batch.epoch;
    feed(pool, 0, 1, center + 10000);
    waitThrough(*adsb, 1, width);
    CHECK(!adsb->current(copied) && !adsb->read(batch) && adsb->stats().rejectedBlocks == 1);
    feed(pool, 0, 2);
    waitThrough(*adsb, 2, width);
    CHECK(adsb->read(batch) && batch.input.generation == 2 && batch.input.centerHz == center);
    CHECK(pool.detach(id, 1s) == Completion::Complete);
    CHECK(adsb->current(batch.epoch)); // EOF may drain a detached binding.
    adsb->retire();
    CHECK(!adsb->current(batch.epoch));
    CHECK(pool.producerStats()->droppedIncomingBlocks == 0);
    std::puts("PASS bounded ring: one overflow, two stale batches, retune and EOF");
}

struct SlowAdsb : IqConsumer {
    AdsbPoolConsumer adsb{rate, center, 4};
    std::atomic<bool> hold{true}, entered{false};

    ConsumerSpec spec() const override { return adsb.spec(); }
    void gap(const IqGap& gap) override { adsb.gap(gap); }
    void reconfigure(const BlockMeta& meta) override { adsb.reconfigure(meta); }
    void process(const cf32* samples, const BlockMeta& meta) override {
        if (hold.load()) {
            const auto saved = meta;
            const auto sample = samples[0];
            entered.store(true);
            waitFor([&] { return !hold.load(); });
            CHECK(meta.first == saved.first && meta.generation == saved.generation);
            CHECK(meta.centerHz == saved.centerHz && samples[0] == sample);
        }
        adsb.process(samples, meta);
    }
};

void slowIsolation() {
    IqPool pool;
    auto slow = std::make_shared<SlowAdsb>();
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
    waitThrough(slow->adsb, 1, 40 * width);
    CHECK(pool.stop(1s) == Completion::Complete);
    CHECK(pool.producerStats()->droppedIncomingBlocks == 0);
    CHECK(pool.consumerStats(fastId)->skippedBlocks == 0);
    const auto skipped = pool.consumerStats(slowId)->skippedBlocks;
    CHECK(skipped == 38 && slow->adsb.stats().poolSkippedBlocks == skipped);
    CHECK(slow->adsb.stats().unlocated == 1);
    AdsbPoolBatch batch;
    CHECK(slow->adsb.read(batch) && batch.input.generation == 1 && batch.input.first == 39 * width);
    CHECK(!slow->adsb.read(batch) && slow->adsb.stats().staleBlocks == 1);
    std::printf("PASS slow ADS-B isolation: producer drops=0, peer skips=0, ADS-B skips=%llu\n",
                static_cast<unsigned long long>(skipped));
}

void retireWhileLeased(bool stop) {
    IqPool pool;
    auto slow = std::make_shared<SlowAdsb>();
    const auto id = attach(pool, slow);
    feed(pool, 0);
    waitFor([&] { return slow->entered.load(); });
    slow->adsb.retire();
    const auto result = stop ? pool.stop(1ms) : pool.detach(id, 1ms);
    CHECK(result == Completion::TimedOut);
    slow->hold.store(false);
    const auto final = stop ? pool.stop(1s) : pool.detach(id, 1s);
    CHECK(final == Completion::Complete);
    AdsbPoolBatch batch;
    CHECK(!slow->adsb.read(batch));
    std::printf("PASS retire and %s while an ADS-B lease is held\n", stop ? "stop" : "detach");
}

void spscRace() {
    IqPool pool({11, width, 2, 8});
    auto adsb = std::make_shared<AdsbPoolConsumer>(rate, center, 3);
    const auto id = attach(pool, adsb);
    std::atomic<bool> done{false};
    std::atomic<uint64_t> copies{0};
    std::thread reader([&] {
        AdsbPoolBatch batch;
        while (!done.load()) {
            const auto sequence = adsb->outputSignal().sequence();
            if (!adsb->read(batch)) {
                adsb->outputSignal().wait(sequence, 5);
                continue;
            }
            CHECK(batch.input.count == width && batch.input.centerHz == center);
            for (uint32_t i = 0; i < batch.input.count; ++i)
                CHECK(std::isfinite(batch.magnitudes[i]) && batch.magnitudes[i] > 0);
            if (++copies % 11 == 0) std::this_thread::sleep_for(100us);
        }
    });
    constexpr uint64_t blocks = 20000;
    for (uint64_t n = 0; n < blocks; ++n) {
        const auto gen = uint32_t(n / 113);
        feed(pool, n * width, gen);
        waitThrough(*adsb, gen, (n + 1) * width);
    }
    adsb->retire();
    CHECK(pool.detach(id, 1s) == Completion::Complete);
    done.store(true);
    adsb->outputSignal().notify();
    reader.join();
    CHECK(copies > 0 && pool.producerStats()->droppedIncomingBlocks == 0);
    std::printf("PASS SPSC/read/epoch/wake race: %llu blocks, %llu copies, %llu ring drops, zero producer drops\n",
                static_cast<unsigned long long>(blocks), static_cast<unsigned long long>(copies.load()),
                static_cast<unsigned long long>(adsb->stats().overflowBlocks));
}
}

int main() {
    normalizedCu8();
    wideResponse();
    exactCs16();
    dcContinuity();
    unifiedFormats();
    boundedOutput();
    slowIsolation();
    retireWhileLeased(false);
    retireWhileLeased(true);
    spscRace();
}
