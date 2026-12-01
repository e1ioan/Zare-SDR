#include "test_support.h"
#include "iq_convert.h"

#include <limits>
#include <stdexcept>
#include <vector>
#include <time.h>

namespace sdr {
struct IqPoolTestAccess {
    static void pin(IqPool& pool, bool pin) { pool.pinSlotsForTest(pin); }
    static auto counts(const IqPool& pool, IqPool::Handle handle) {
        return pool.waitCountsForTest(handle);
    }
    static void beforeWait(IqPool& pool, void (*hook)(void*), void* context) {
        pool.setBeforeWaitForTest(hook, context);
    }
};
}

namespace test {
namespace {

void converters() {
    CHECK(static_cast<int>(IqFormat::CU8) == 1);
    CHECK(static_cast<int>(IqFormat::CS16_LE) == 2);
    CHECK(static_cast<int>(IqFormat::CF32_LE) == 3);
    std::array<uint8_t, 512> u{};
    std::array<cf32, 256> out{};
    for (unsigned i = 0; i < 256; ++i) {
        u[2 * i] = i;
        u[2 * i + 1] = 255 - i;
    }
    const auto cu8 = convertCu8(u.data(), u.size(), out.size(), out.data(), out.size());
    CHECK(cu8.valid && cu8.clipped == 2);
    for (unsigned i = 0; i < 256; ++i) {
        CHECK(out[i] == cf32((i - 127.5f) / 127.5f, (255 - i - 127.5f) / 127.5f));
    }
    CHECK(!convertCu8(u.data(), u.size() - 1, 256, out.data(), 256).valid);
    CHECK(!convertCu8(u.data(), u.size(), 256, out.data(), 255).valid);
    CHECK(!convertCu8(nullptr, u.size(), 256, out.data(), 256).valid);
    CHECK(!convertCu8(u.data(), u.size(), 256, nullptr, 256).valid);
    CHECK(!convertCu8(u.data(), 0, 0, out.data(), 256).valid);

    // Unaligned wire input. Check every signed code in both I and Q.
    std::vector<uint8_t> wire(4 * kMaxIqComplex + 1);
    std::vector<cf32> full(kMaxIqComplex);
    uint8_t* bytes = wire.data() + 1;
    unsigned railHits = 0;
    for (int base = -32768; base < 32768; base += kMaxIqComplex) {
        for (uint32_t i = 0; i < kMaxIqComplex; ++i) {
            const uint16_t a = static_cast<uint16_t>(base + static_cast<int>(i));
            const uint16_t b = static_cast<uint16_t>(-1 - (base + static_cast<int>(i)));
            bytes[4 * i] = a & 255;
            bytes[4 * i + 1] = a >> 8;
            bytes[4 * i + 2] = b & 255;
            bytes[4 * i + 3] = b >> 8;
        }
        const auto converted = convertCs16(bytes, wire.size() - 1, kMaxIqComplex, full.data(),
                                           full.size(), {RailKind::CodeEndpoints});
        CHECK(converted.valid);
        railHits += converted.clipped;
        for (uint32_t i = 0; i < kMaxIqComplex; ++i) {
            const int code = base + static_cast<int>(i);
            CHECK(full[i] == cf32(code / 32768.0f, (-1 - code) / 32768.0f));
        }
    }
    CHECK(railHits == 2); // -32767 and +32766 are not signed-word endpoints
    const uint8_t custom[]{0, 128, 252, 127, 255, 127, 1, 128};
    const auto declared = convertCs16(custom, sizeof(custom), 2, out.data(), out.size(),
                                      {RailKind::DeclaredSignedCodes, -32768, 32764});
    CHECK(declared.valid && declared.clipped == 1);
    const auto unknown = convertCs16(custom, sizeof(custom), 2, out.data(), out.size());
    CHECK(unknown.valid && unknown.clipped == 0);
    CHECK(!convertCs16(custom, sizeof(custom), 2, out.data(), out.size(),
                       {RailKind::DeclaredSignedCodes, 1, 7}).valid);
    CHECK(!convertCs16(custom, sizeof(custom), 2, out.data(), out.size(),
                       {static_cast<RailKind>(99)}).valid);
    CHECK(!convertCs16(custom, sizeof(custom) - 1, 2, out.data(), out.size()).valid);
    CHECK(!convertCs16(custom, sizeof(custom), kMaxIqComplex + 1, out.data(), out.size()).valid);
}

void validationAndClock() {
    for (const auto bad : {IqPool::Config{7, 8, 6}, IqPool::Config{3, 0, 1},
                           IqPool::Config{IqPool::Config::kMaxSlots + 1, 8, 1}, IqPool::Config{3, 8, 0},
                           IqPool::Config{8, kMaxIqComplex + 1, 6}, IqPool::Config{9, 8, 7}}) {
        try {
            IqPool unused(bad);
            CHECK(false);
        } catch (const std::invalid_argument&) {
        }
    }
    IqPool pool;
    auto observer = std::make_shared<Observer>();
    CHECK(pool.attach(nullptr).status == IqPool::AttachStatus::InvalidConsumer);
    CHECK(pool.attach(observer, 1).status == IqPool::AttachStatus::UnsupportedPriority);
    const auto id = attach(pool, observer);
    CHECK(pool.attach(observer).status == IqPool::AttachStatus::AlreadyAttached);
    CHECK(pool.detach({}, 0ms) == Completion::InvalidHandle);
    CHECK(pool.detach(id, -1ms) == Completion::InvalidTimeout);
    CHECK(pool.stop(25h) == Completion::InvalidTimeout);
    CHECK(pool.pushCu8(nullptr, 2, 1, input(0)) == Push::Invalid);
    const uint8_t two[]{0, 255};
    CHECK(pool.pushCu8(two, 2, 0, input(0)) == Push::Invalid);
    CHECK(pool.pushCu8(two, 1, 1, input(0)) == Push::Invalid);
    auto invalid = input(0);
    invalid.sampleRate = 0;
    CHECK(push(pool, invalid) == Push::Invalid);
    invalid = input(0);
    invalid.centerHz = -1;
    CHECK(push(pool, invalid) == Push::Invalid);
    CHECK(push(pool, input(std::numeric_limits<uint64_t>::max())) == Push::Invalid);

    std::vector<uint8_t> raw(2 * kMaxIqComplex, 128);
    raw.front() = 0;
    raw.back() = 255;
    CHECK(pool.pushCu8(raw.data(), raw.size(), kMaxIqComplex, input(13)) == Push::Published);
    std::fill(raw.begin(), raw.end(), 42); // pool must own its copy by return
    waitFor([&] { return observer->count.load() == 1; });
    CHECK(push(pool, input(13)) == Push::OutOfOrder);
    CHECK(push(pool, input(12 + kMaxIqComplex)) == Push::OutOfOrder);
    auto changed = input(13 + kMaxIqComplex);
    ++changed.sampleRate;
    CHECK(push(pool, changed) == Push::Invalid);
    changed = input(13 + kMaxIqComplex);
    ++changed.centerHz;
    CHECK(push(pool, changed) == Push::Invalid);
    const uint8_t cs16[]{0, 128, 255, 127, 1, 0, 2, 0};
    CHECK(pool.pushCs16(cs16, sizeof(cs16), 2, changed) == Push::Invalid);
    const auto second = 18 + kMaxIqComplex;
    CHECK(push(pool, input(second, 0, true)) == Push::Published);
    waitFor([&] { return observer->count.load() == 2; });
    const InputMeta retune{3, 5120000, 125000000, 7, false};
    CHECK(pool.pushCs16(cs16, sizeof(cs16), 2, retune, {RailKind::CodeEndpoints}) == Push::Published);
    waitFor([&] { return observer->count.load() == 3; });
    CHECK(push(pool, input(second + 1, 0)) == Push::OutOfOrder);
    auto railsChanged = retune;
    railsChanged.first += 2;
    CHECK(pool.pushCs16(cs16, sizeof(cs16), 2, railsChanged) == Push::Invalid);
    const auto nearEnd = input(std::numeric_limits<uint64_t>::max() - 1, 8);
    CHECK(push(pool, nearEnd) == Push::Published);
    waitFor([&] { return observer->count.load() == 4; });
    CHECK(pool.detach(id, 1s) == Completion::Complete);

    CHECK(observer->seen[0].first == 13 && observer->seen[0].count == kMaxIqComplex);
    CHECK(observer->seen[0].clipped == 2 && observer->seen[0].fullScale == 1);
    CHECK(observer->firstSamples[0] == cf32(-1, (128 - 127.5f) / 127.5f));
    CHECK(observer->lastSamples[0] == cf32((128 - 127.5f) / 127.5f, 1));
    CHECK(observer->seen[2].sourceFormat == IqFormat::CS16_LE && observer->seen[2].fullScale == 1);
    CHECK(observer->seen[2].generation == 7 && observer->seen[2].centerHz == 125000000);
    CHECK(observer->seen[2].sampleRate == 5120000 && observer->seen[2].discontinuity);
    CHECK(observer->firstSamples[2] == cf32(-1, 32767 / 32768.0f));
    CHECK(observer->lastSamples[2] == cf32(1 / 32768.0f, 2 / 32768.0f));
    CHECK(observer->configCount == 3 && observer->gapCount == 1);
    CHECK(observer->gaps[0].missing->first == 13 + kMaxIqComplex);
    CHECK(observer->gaps[0].missing->end == second && observer->gaps[0].unlocated);
    const auto p = *pool.producerStats();
    CHECK(p.publishedBlocks == 4 && p.publishedSamples == kMaxIqComplex + 4);
    CHECK(p.invalidInputs == 10 && p.outOfOrderInputs == 3 && p.droppedIncomingBlocks == 0);
    CHECK(p.railHits == 5 && p.samplesWithKnownRails == kMaxIqComplex + 4);
    const auto c = *pool.consumerStats(id);
    CHECK(c.blocks == 4 && c.samples == p.publishedSamples && c.knownMissingSamples == 5);
    CHECK(c.gaps == 1 && c.unlocatedGaps == 1 && c.skippedBlocks == 0);
    auto newer = std::make_shared<Observer>();
    const auto newId = attach(pool, newer);
    CHECK(newId.slot == id.slot && newId.ticket != id.ticket);
    CHECK(!pool.consumerStats(id) && pool.detach(id, 0ms) == Completion::InvalidHandle);
    waitFor([&] { return newer->count.load() == 1; });
    CHECK(pool.stop(1s) == Completion::Complete);
    CHECK(newer->seen[0].first == nearEnd.first && newer->configCount == 1 && newer->gapCount == 0);
    CHECK(pool.consumerStats(newId)->blocks == 1);
}

void isolationAndRetune() {
    IqPool pool;
    auto slow = std::make_shared<Observer>();
    slow->hold.store(true);
    const auto slowId = attach(pool, slow);
    std::array<std::shared_ptr<Observer>, 5> fast{};
    std::array<IqPool::Handle, 5> ids{};
    for (size_t i = 0; i < fast.size(); ++i) {
        fast[i] = std::make_shared<Observer>();
        ids[i] = attach(pool, fast[i]);
    }
    CHECK(pool.attach(std::make_shared<Observer>()).status == IqPool::AttachStatus::Full);
    CHECK(push(pool, input(0)) == Push::Published);
    waitFor([&] { return slow->entered.load(); });
    for (uint64_t ordinal = 1; ordinal <= 36; ++ordinal) {
        for (const auto& worker : fast) {
            waitFor([&] { return worker->count.load() == ordinal; });
        }
        const auto generation = ordinal >= 10 ? 1U : 0U;
        auto meta = input(ordinal, generation);
        meta.sampleRate += generation * 3120000;
        meta.centerHz += generation * 10000;
        CHECK(push(pool, meta, ordinal, 255 - ordinal) == Push::Published);
    }
    for (const auto& worker : fast) {
        waitFor([&] { return worker->count.load() == 37; });
    }
    waitFor([&] {
        const auto stats = pool.consumerStats(slowId);
        return stats && stats->leaseOverdue;
    });
    slow->hold.store(false);
    waitFor([&] { return slow->count.load() == 2; });
    CHECK(pool.stop(1s) == Completion::Complete);
    for (const auto id : ids) {
        const auto stats = *pool.consumerStats(id);
        CHECK(stats.blocks == 37 && stats.skippedBlocks == 0 && stats.gaps == 0);
    }
    const auto slowStats = *pool.consumerStats(slowId);
    CHECK(slowStats.blocks == 2 && slowStats.skippedBlocks == 35);
    CHECK(pool.skippedReaderBlocks() == slowStats.skippedBlocks);
    CHECK(slowStats.knownSkippedSamples == 35 && slowStats.longLeases > 0 && !slowStats.leaseOverdue);
    CHECK(slow->configCount == 2 && slow->gapCount == 1 && slow->seen[1].first == 36);
    CHECK(slow->gaps[0].unlocated && !slow->gaps[0].missing);
    CHECK(slow->gaps[0].skippedBlocks == 35 && slow->gaps[0].skippedSamples == 35);
    CHECK(slow->seen[1].generation == 1 && slow->seen[1].sampleRate == 5120000);
    CHECK(pool.producerStats()->droppedIncomingBlocks == 0);
}

void exhaustionAndCoalescing() {
    IqPool pool({3, 1, 1});
    auto worker = std::make_shared<Observer>();
    worker->hold.store(true);
    const auto id = attach(pool, worker);
    CHECK(push(pool, input(10)) == Push::Published);
    waitFor([&] { return worker->entered.load(); });
    IqPoolTestAccess::pin(pool, true);
    CHECK(push(pool, input(11, 0, true)) == Push::Exhausted);
    CHECK(push(pool, input(11, 0, true)) == Push::OutOfOrder);
    CHECK(push(pool, input(13)) == Push::Exhausted);
    IqPoolTestAccess::pin(pool, false);
    // Force one gap with drops, a source gap, skipped published blocks and an
    // explicit boundary that was itself dropped. The clock range is their union.
    for (uint64_t first = 15; first <= 24; ++first) {
        CHECK(push(pool, input(first)) == Push::Published);
    }
    CHECK(pool.producerStats()->droppedIncomingBlocks == 2);
    worker->hold.store(false);
    waitFor([&] { return worker->count.load() == 2; });
    IqPoolTestAccess::pin(pool, true);
    CHECK(push(pool, input(25)) == Push::Exhausted);
    IqPoolTestAccess::pin(pool, false);
    CHECK(push(pool, input(26)) == Push::Published);
    waitFor([&] { return worker->count.load() == 3; });
    CHECK(push(pool, input(27)) == Push::Published);
    waitFor([&] { return worker->count.load() == 4; });
    CHECK(pool.stop(1s) == Completion::Complete);
    const auto stats = *pool.consumerStats(id);
    const auto p = *pool.producerStats();
    CHECK(p.droppedIncomingBlocks == 3 && p.droppedIncomingSamples == 3 && p.publishedBlocks == 13);
    CHECK(worker->gapCount == 2 && stats.gaps == 2 && stats.unlocatedGaps == 1);
    CHECK(worker->gaps[0].missing->first == 11 && worker->gaps[0].missing->end == 24);
    CHECK(worker->gaps[0].skippedSamples == 9 && worker->gaps[0].incomingDroppedBlocks == 2);
    CHECK(worker->gaps[0].unlocated && !worker->seen[1].discontinuity);
    CHECK(worker->gaps[1].missing->first == 25 && worker->gaps[1].missing->end == 26);
    CHECK(worker->gaps[1].incomingDroppedBlocks == 1 && worker->seen[2].discontinuity);
    CHECK(!worker->seen[3].discontinuity && stats.knownMissingSamples == 14);
}

struct Throwing : IqConsumer {
    explicit Throwing(int stage) : stage(stage) {}
    ConsumerSpec spec() const override {
        if (stage == 0) {
            throw 1;
        }
        if (stage == 1) {
            return {ConsumerSpec::Kind::Channel, 120910000,
                    std::numeric_limits<float>::infinity(), 64000};
        }
        return {};
    }
    void process(const cf32*, const BlockMeta&) override {
        if (stage == 2) {
            throw 2;
        }
        processed.store(true);
    }
    void reconfigure(const BlockMeta&) override {
        if (stage == 3) {
            throw 3;
        }
    }
    void gap(const IqGap&) override { throw 4; }
    int stage;
    std::atomic<bool> processed{false};
};

struct ShutdownGate {
    void block() noexcept {
        entered.store(true);
        waitFor([&] { return release.load(); });
    }

    std::atomic<bool> entered{false}, release{false};
};

void blockingWakeup() {
    ShutdownGate beforeWait;
    IqPool racing;
    IqPoolTestAccess::beforeWait(racing, [](void* context) {
        static_cast<ShutdownGate*>(context)->block();
    }, &beforeWait);
    auto observer = std::make_shared<Observer>();
    const auto id = attach(racing, observer);
    waitFor([&] { return beforeWait.entered.load(); });
    // The worker has already read the expected futex value. No second push
    // rescues it if the first publish falls in the check-to-sleep window.
    CHECK(push(racing, input(0)) == Push::Published);
    beforeWait.release.store(true);
    waitFor([&] { return observer->count.load() == 1; });
    CHECK(IqPoolTestAccess::counts(racing, id).mismatches == 1);
    CHECK(racing.stop(1s) == Completion::Complete);

    IqPool sleeping;
    const auto detached = attach(sleeping, std::make_shared<Observer>());
    const auto stopped = attach(sleeping, std::make_shared<Observer>());
    waitFor([&] {
        return IqPoolTestAccess::counts(sleeping, detached).parks &&
               IqPoolTestAccess::counts(sleeping, stopped).parks;
    });
    std::this_thread::sleep_for(20ms);
    CHECK(sleeping.detach(detached, 1s) == Completion::Complete);
    CHECK(IqPoolTestAccess::counts(sleeping, detached).wakes == 1);
    CHECK(IqPoolTestAccess::counts(sleeping, stopped).wakes == 0);
    CHECK(sleeping.stop(1s) == Completion::Complete);
    CHECK(IqPoolTestAccess::counts(sleeping, stopped).wakes == 1);
}

struct ExitGate {
    ~ExitGate() {
        if (gate) {
            gate->block();
        }
    }
    ShutdownGate* gate = nullptr;
};

struct SlowCleanup : IqConsumer {
    SlowCleanup(ShutdownGate& destructorGate, ShutdownGate& threadExitGate, std::atomic<bool>& ready)
        : destructorGate(destructorGate), threadExitGate(threadExitGate), ready(ready) {}
    ~SlowCleanup() override { destructorGate.block(); }
    ConsumerSpec spec() const override { return {}; }
    void process(const cf32*, const BlockMeta&) override {
        thread_local ExitGate threadLocal;
        threadLocal.gate = &threadExitGate;
        ready.store(true);
    }
    ShutdownGate& destructorGate;
    ShutdownGate& threadExitGate;
    std::atomic<bool>& ready;
};

void lifecycle() {
    ShutdownGate clientDestructor, threadLocalDestructor;
    std::atomic<bool> ready{false};
    IqPool cleanup;
    const auto cleanupId = attach(cleanup, std::make_shared<SlowCleanup>(
        clientDestructor, threadLocalDestructor, ready));
    CHECK(push(cleanup, input(0)) == Push::Published);
    waitFor([&] { return ready.load(); });
    CHECK(cleanup.detach(cleanupId, 2ms) == Completion::TimedOut);
    waitFor([&] { return clientDestructor.entered.load(); });
    clientDestructor.release.store(true);
    waitFor([&] { return threadLocalDestructor.entered.load(); });
    CHECK(cleanup.stop(2ms) == Completion::TimedOut);
    threadLocalDestructor.release.store(true);
    CHECK(cleanup.stop(1s) == Completion::Complete);

    IqPool pool({4, 8, 2});
    auto worker = std::make_shared<Observer>();
    worker->hold.store(true);
    const auto id = attach(pool, worker);
    CHECK(push(pool, input(0)) == Push::Published);
    waitFor([&] { return worker->entered.load(); });
    CHECK(pool.detach(id, 2ms) == Completion::TimedOut);
    CHECK(worker->count.load() == 0);
    CHECK(pool.attach(worker).status == IqPool::AttachStatus::AlreadyAttached);
    CHECK(push(pool, input(1, 1)) == Push::Published);
    std::thread release([&] {
        std::this_thread::sleep_for(5ms);
        worker->hold.store(false);
    });
    CHECK(pool.detach(id, 1s) == Completion::Complete);
    release.join();
    CHECK(worker->count.load() == 1 && worker->seen[0].generation == 0);

    auto stopped = std::make_shared<Observer>();
    stopped->hold.store(true);
    const auto stoppedId = attach(pool, stopped);
    waitFor([&] { return stopped->entered.load(); });
    // The producer's last call completed before the simulated source failure.
    CHECK(pool.stop(2ms) == Completion::TimedOut);
    CHECK(push(pool, input(2, 1)) == Push::Stopped);
    CHECK(pool.attach(std::make_shared<Observer>()).status == IqPool::AttachStatus::Stopped);
    CHECK(stopped->count.load() == 0);
    stopped->hold.store(false);
    CHECK(pool.stop(1s) == Completion::Complete);
    CHECK(stopped->count.load() == 1 && pool.consumerStats(stoppedId)->blocks == 1);
    CHECK(pool.stop(0ms) == Completion::Complete);
    const auto waits = *pool.stopStats();
    CHECK(waits.waits >= 2 && waits.timeouts == 2 && waits.maxWaitNs > 0);

    // Destructor is the blocking fallback, including after a stop timeout.
    auto retiring = std::make_shared<Observer>();
    retiring->hold.store(true);
    auto owner = std::make_unique<IqPool>();
    attach(*owner, retiring);
    CHECK(push(*owner, input(0)) == Push::Published);
    waitFor([&] { return retiring->entered.load(); });
    CHECK(owner->stop(0ms) == Completion::TimedOut);
    std::atomic<bool> destroying{false}, destroyed{false};
    std::thread destroy([&] {
        destroying.store(true);
        owner.reset();
        destroyed.store(true);
    });
    waitFor([&] { return destroying.load(); });
    CHECK(!destroyed.load());
    retiring->hold.store(false);
    destroy.join();
    CHECK(destroyed.load() && retiring->count.load() == 1);

    IqPool failures({4, 8, 2});
    auto healthy = std::make_shared<Observer>();
    const auto healthyId = attach(failures, healthy);
    for (int stage : {0, 1}) {
        CHECK(failures.attach(std::make_shared<Throwing>(stage)).status ==
              IqPool::AttachStatus::InvalidConsumer);
    }
    CHECK(push(failures, input(0)) == Push::Published);
    for (int stage : {2, 3, 4}) {
        auto throwing = std::make_shared<Throwing>(stage);
        const auto failed = attach(failures, throwing);
        if (stage == 4) {
            waitFor([&] { return throwing->processed.load(); });
            CHECK(push(failures, input(2)) == Push::Published);
        }
        waitFor([&] {
            const auto stats = failures.consumerStats(failed);
            return stats && stats->callbackFailures == 1;
        });
        CHECK(failures.detach(failed, 1s) == Completion::Complete);
    }
    waitFor([&] { return healthy->count.load() == 2; });
    CHECK(failures.stop(1s) == Completion::Complete);
    CHECK(failures.consumerStats(healthyId)->callbackFailures == 0);
}

}  // namespace

void deterministic() {
    converters();
    validationAndClock();
    isolationAndRetune();
    exhaustionAndCoalescing();
    blockingWakeup();
    lifecycle();
    std::puts("PASS deterministic converters, validation, isolation, retune, exhaustion, coalescing, blocking wakeup, lifecycle");
}

void wakeTiming() {
    using Clock = std::chrono::steady_clock;
    using Seconds = std::chrono::duration<double>;
    struct Counter : IqConsumer {
        ConsumerSpec spec() const override { return {}; }
        void process(const cf32*, const BlockMeta& meta) override {
            through.store(meta.first + 1, std::memory_order_relaxed);
        }
        std::atomic<uint64_t> through{0};
    };
    const auto cpuTime = [] {
        timespec time{};
        CHECK(clock_gettime(CLOCK_PROCESS_CPUTIME_ID, &time) == 0);
        return std::chrono::seconds(time.tv_sec) + std::chrono::nanoseconds(time.tv_nsec);
    };
    IqPool pool;
    std::array<std::shared_ptr<Counter>, 6> consumers;
    std::array<IqPool::Handle, 6> handles;
    for (size_t i = 0; i < handles.size(); ++i) {
        consumers[i] = std::make_shared<Counter>();
        handles[i] = attach(pool, consumers[i]);
    }
    const auto wakes = [&] {
        std::array<uint64_t, 6> counts{};
        for (size_t i = 0; i < handles.size(); ++i) {
            counts[i] = IqPoolTestAccess::counts(pool, handles[i]).wakes;
        }
        return counts;
    };
    for (const auto handle : handles) {
        waitFor([&] { return IqPoolTestAccess::counts(pool, handle).parks; });
    }
    const auto idleWakes = wakes();
    const auto idleStart = Clock::now();
    const auto cpuStart = cpuTime();
    std::this_thread::sleep_until(idleStart + 3s);
    const double cpuSeconds = Seconds(cpuTime() - cpuStart).count();
    const double idleSeconds = Seconds(Clock::now() - idleStart).count();
    const auto pacedWakes = wakes();
    uint64_t idleTotal = 0;
    for (size_t i = 0; i < handles.size(); ++i) {
        idleTotal += pacedWakes[i] - idleWakes[i];
    }
    std::printf("idle workers=%zu wall_s=%.6f cpu_ms=%.6f core_pct=%.6f wakes=%llu wake_hz=%.6f\n",
                handles.size(), idleSeconds, cpuSeconds * 1000, cpuSeconds * 100 / idleSeconds,
                static_cast<unsigned long long>(idleTotal), idleTotal / idleSeconds);
    CHECK(cpuSeconds / idleSeconds < 0.01 && idleTotal / idleSeconds < 100);

    constexpr uint64_t blocks = 375;
    constexpr auto period = 8ms;
    const auto pacedStart = Clock::now();
    for (uint64_t i = 0; i < blocks; ++i) {
        std::this_thread::sleep_until(pacedStart + (i + 1) * period);
        CHECK(push(pool, input(i)) == Push::Published);
    }
    for (const auto& consumer : consumers) {
        waitFor([&] { return consumer->through.load(std::memory_order_relaxed) == blocks; });
    }
    const auto finalWakes = wakes(); // exclude cancellation wakeups
    const double pacedSeconds = Seconds(Clock::now() - pacedStart).count();
    std::printf("paced blocks=%llu wall_s=%.6f publish_hz=%.6f\n",
                static_cast<unsigned long long>(blocks), pacedSeconds, blocks / pacedSeconds);
    CHECK(blocks / pacedSeconds >= 124 && blocks / pacedSeconds <= 126);
    uint64_t pacedTotal = 0;
    for (size_t i = 0; i < handles.size(); ++i) {
        const uint64_t count = finalWakes[i] - pacedWakes[i];
        pacedTotal += count;
        std::printf("paced worker=%zu wakes=%llu wake_hz=%.6f\n",
                    i, static_cast<unsigned long long>(count), count / pacedSeconds);
        CHECK(count >= blocks * 4 / 5 && count <= blocks * 6 / 5);
    }
    std::printf("PASS wake timing paced_wake_hz=%.6f\n", pacedTotal / pacedSeconds);
    CHECK(pool.stop(1s) == Completion::Complete);
}

}  // namespace test
