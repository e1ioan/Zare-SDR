#include "test_support.h"

#include <algorithm>
#include <cinttypes>

namespace test {
namespace {

uint64_t random(uint64_t& state) {
    state ^= state << 13;
    state ^= state >> 7;
    state ^= state << 17;
    return state;
}

struct Fixture {
    explicit Fixture(uint64_t seed) : seed(seed) {
        auto rng = seed;
        for (unsigned i = 0; i < counts.size(); ++i) {
            counts[i] = i + 1;
        }
        for (unsigned i = counts.size() - 1; i > 0; --i) {
            std::swap(counts[i], counts[random(rng) % (i + 1)]);
        }
        for (unsigned i = 0; i < counts.size(); ++i) {
            prefix[i + 1] = prefix[i] + counts[i];
        }
    }

    uint32_t count(uint64_t ordinal) const { return counts[ordinal % 8]; }
    uint64_t samplePrefix(uint64_t ordinal) const {
        return 36 * (ordinal / 8) + prefix[ordinal % 8];
    }
    uint64_t first(uint64_t ordinal) const {
        return samplePrefix(ordinal) + 3 * (ordinal / 512);
    }
    uint64_t ordinalAt(uint64_t firstSample) const {
        constexpr uint64_t span = 36 * 64 + 3;
        const uint64_t group = firstSample / span;
        const uint64_t sub = (firstSample % span) / 36;
        const uint64_t offset = (firstSample % span) % 36;
        for (uint64_t i = 0; i < 8; ++i) {
            if (prefix[i] == offset) {
                const uint64_t ordinal = 512 * group + 8 * sub + i;
                CHECK(first(ordinal) == firstSample);
                return ordinal;
            }
        }
        CHECK(false);
        return 0;
    }
    uint32_t generation(uint64_t ordinal) const {
        const auto group = ordinal / 4096;
        const auto jitter = (group * 7919 ^ seed) % 64;
        return group && ordinal % 4096 < jitter ? group - 1 : group;
    }
    bool marked(uint64_t ordinal) const { return ordinal % 4093 == seed % 4093; }
    bool markedBetween(uint64_t from, uint64_t to) const {
        const auto untilMark = (4093 + seed % 4093 - from % 4093) % 4093;
        return to - from >= untilMark;
    }
    static uint16_t wireCode(uint64_t ordinal, uint32_t scalar) {
        return static_cast<uint16_t>((ordinal * 331 + scalar * 197 + (ordinal >> 13)) & 65535);
    }
    static float level(uint16_t word, bool cs16) {
        const int32_t signedWord = word < 32768 ? word : static_cast<int32_t>(word) - 65536;
        return cs16 ? signedWord / 32768.0f : ((word & 255) - 127.5f) / 127.5f;
    }
    static uint32_t rate(uint32_t generation) {
        constexpr uint32_t rates[]{1024000, 2000000, 5120000};
        return rates[generation % 3];
    }
    uint64_t seed;
    std::array<uint32_t, 8> counts{};
    std::array<uint32_t, 9> prefix{};
};

struct Checker : IqConsumer {
    Checker(const Fixture& fixture, uint64_t rng, bool delayed)
        : fixture(fixture), rng(rng), delayed(delayed) {}

    ConsumerSpec spec() const override { return {}; }

    void gap(const IqGap& event) override {
        CHECK(!pendingGap);
        pendingGap = event;
    }

    void reconfigure(const BlockMeta& meta) override {
        CHECK(!configured || meta.generation > *configured);
        configured = meta.generation;
        ++reconfigurations;
    }

    void process(const cf32* samples, const BlockMeta& meta) override {
        const uint64_t ordinal = fixture.ordinalAt(meta.first);
        const uint32_t generation = fixture.generation(ordinal);
        const bool cs16 = generation & 1;
        CHECK(configured == generation && meta.generation == generation);
        CHECK(meta.centerHz == 120910000 + generation && meta.sampleRate == Fixture::rate(generation));
        CHECK(meta.count == fixture.count(ordinal) && meta.fullScale == 1.0f);
        CHECK(meta.sourceFormat == (cs16 ? IqFormat::CS16_LE : IqFormat::CU8));
        CHECK(meta.discontinuity == (fixture.marked(ordinal) ||
              (ordinal && (ordinal % 512 == 0 || fixture.generation(ordinal - 1) != generation))));

        const auto delay = random(rng);
        if (delayed && (delay & 127) == 0) {
            ++sleeps;
            std::this_thread::sleep_for(std::chrono::microseconds(5 + (delay >> 16) % 150));
        } else if ((delay & 8191) == 3) {
            ++yields;
            std::this_thread::yield();
        }
        for (uint32_t i = 0; i < meta.count; ++i) {
            CHECK(samples[i] == cf32(Fixture::level(Fixture::wireCode(ordinal, 2 * i), cs16),
                                    Fixture::level(Fixture::wireCode(ordinal, 2 * i + 1), cs16)));
        }

        if (last) {
            CHECK(ordinal > *last);
            const auto previousGeneration = fixture.generation(*last);
            const uint64_t skippedBlocks = ordinal - *last - 1;
            const uint64_t skippedSamples = fixture.samplePrefix(ordinal) -
                                            fixture.samplePrefix(*last + 1);
            const uint64_t previousEnd = fixture.first(*last) + fixture.count(*last);
            const bool known = generation == previousGeneration && meta.first > previousEnd;
            const bool unlocated = fixture.markedBetween(*last + 1, ordinal) ||
                                   (generation != previousGeneration && skippedBlocks);
            CHECK(pendingGap.has_value() == (known || unlocated));
            if (pendingGap) {
                CHECK(pendingGap->previousGeneration == previousGeneration);
                CHECK(pendingGap->nextGeneration == generation);
                CHECK(pendingGap->skippedBlocks == skippedBlocks);
                CHECK(pendingGap->skippedSamples == skippedSamples);
                CHECK(pendingGap->incomingDroppedBlocks == 0);
                CHECK(pendingGap->unlocated == unlocated && pendingGap->missing.has_value() == known);
                if (known) {
                    CHECK(pendingGap->missing->first == previousEnd && pendingGap->missing->end == meta.first);
                    missing += meta.first - previousEnd;
                }
            }
            skipped += skippedBlocks;
            skippedComplex += skippedSamples;
        } else if (pendingGap) {
            CHECK(pendingGap->unlocated && !pendingGap->missing && !pendingGap->skippedSamples);
            CHECK(!pendingGap->incomingDroppedBlocks);
            initialUnknown = pendingGap->skippedBlocks;
        }
        gaps += pendingGap.has_value();
        unlocatedGaps += pendingGap && pendingGap->unlocated;
        pendingGap.reset();
        last = ordinal;
        ++blocks;
        complex += meta.count;
        observed.store(ordinal + 1, std::memory_order_release);
    }

    void check(const IqPool& pool, IqPool::Handle id) const {
        const auto stat = *pool.consumerStats(id);
        CHECK(stat.blocks == blocks && stat.samples == complex);
        CHECK(stat.skippedBlocks == skipped + initialUnknown && stat.knownSkippedSamples == skippedComplex);
        CHECK(stat.skipsWithUnknownSampleCount == initialUnknown);
        CHECK(stat.gaps == gaps && stat.unlocatedGaps == unlocatedGaps && stat.knownMissingSamples == missing);
        CHECK(stat.callbackFailures == 0 && !stat.leaseOverdue && stat.longLeases <= stat.blocks + 1);
    }

    const Fixture& fixture;
    uint64_t rng;
    bool delayed;
    std::optional<uint32_t> configured;
    std::optional<IqGap> pendingGap;
    std::optional<uint64_t> last;
    std::atomic<uint64_t> observed{0};
    uint64_t blocks = 0, complex = 0, skipped = 0, skippedComplex = 0, initialUnknown = 0;
    uint64_t missing = 0, gaps = 0, unlocatedGaps = 0, reconfigurations = 0, sleeps = 0, yields = 0;
};

}  // namespace

void stress(uint64_t total, uint64_t seed) {
    const Fixture fixture(seed);
    IqPool pool;
    auto fast = std::make_shared<Checker>(fixture, seed ^ 17, false);
    auto slow = std::make_shared<Checker>(fixture, seed ^ 31, true);
    const auto fastId = attach(pool, fast);
    const auto slowId = attach(pool, slow);
    std::atomic<uint64_t> progress{0};
    std::atomic<bool> finished{false};

    uint64_t sourceRailHits = 0, sourceKnownRailComplex = 0, retunes = 0, marks = 0;
    uint64_t dynamicAttachments = 0, dynamicBlocks = 0, dynamicSkips = 0, dynamicInitialUnknown = 0;
    uint64_t liveSnapshots = 0, busySnapshots = 0;
    std::thread producer([&] {
        uint32_t previousGeneration = 0;
        uint64_t rng = seed;
        for (uint64_t ordinal = 0; ordinal < total; ++ordinal) {
            const uint32_t generation = fixture.generation(ordinal);
            const bool cs16 = generation & 1;
            retunes += generation != previousGeneration;
            previousGeneration = generation;
            const auto count = fixture.count(ordinal);
            const InputMeta meta{fixture.first(ordinal), Fixture::rate(generation),
                                 120910000 + generation, generation, fixture.marked(ordinal)};
            marks += meta.discontinuity;
            std::array<uint8_t, 32> raw{};
            for (uint32_t i = 0; i < count; ++i) {
                const uint16_t a = Fixture::wireCode(ordinal, 2 * i);
                const uint16_t b = Fixture::wireCode(ordinal, 2 * i + 1);
                if (cs16) {
                    raw[4 * i] = a & 255;
                    raw[4 * i + 1] = a >> 8;
                    raw[4 * i + 2] = b & 255;
                    raw[4 * i + 3] = b >> 8;
                } else {
                    raw[2 * i] = a & 255;
                    raw[2 * i + 1] = b & 255;
                    sourceRailHits += raw[2 * i] == 0 || raw[2 * i] == 255 ||
                                      raw[2 * i + 1] == 0 || raw[2 * i + 1] == 255;
                }
            }
            sourceKnownRailComplex += cs16 ? 0 : count;
            CHECK((cs16 ? pool.pushCs16(raw.data(), 4 * count, count, meta)
                        : pool.pushCu8(raw.data(), 2 * count, count, meta)) == Push::Published);
            if (ordinal == 0) {
                waitFor([&] { return fast->observed.load() && slow->observed.load(); });
            }
            if ((ordinal & 255) == 0) {
                progress.store(ordinal + 1, std::memory_order_release);
                const auto delay = random(rng);
                if ((delay & 31) == 0) {
                    std::this_thread::sleep_for(std::chrono::microseconds(10 + (delay >> 8) % 70));
                }
            }
        }
        progress.store(total, std::memory_order_release);
        finished.store(true, std::memory_order_release);
    });

    auto changing = std::make_shared<Checker>(fixture, seed ^ 81, true);
    auto changingId = attach(pool, changing);
    uint64_t controlRng = seed ^ 417;
    uint64_t nextAttach = 2048 + random(controlRng) % 8192;
    uint64_t previousPublished = 0;
    uint64_t previousConsumed = 0;
    while (!finished.load(std::memory_order_acquire)) {
        const auto producerStat = pool.producerStats();
        const auto consumerStat = pool.consumerStats(fastId);
        liveSnapshots += producerStat.has_value() + consumerStat.has_value();
        busySnapshots += !producerStat + !consumerStat;
        if (producerStat) {
            const auto& s = *producerStat;
            CHECK(s.publishedBlocks >= previousPublished);
            CHECK(s.publishedSamples == fixture.samplePrefix(s.publishedBlocks));
            CHECK(s.droppedIncomingBlocks == 0 && s.railHits <= s.samplesWithKnownRails);
            previousPublished = s.publishedBlocks;
        }
        if (consumerStat) {
            const auto& s = *consumerStat;
            CHECK(s.blocks >= previousConsumed && s.skipsWithUnknownSampleCount == 0);
            CHECK(s.samples + s.knownSkippedSamples == fixture.samplePrefix(s.blocks + s.skippedBlocks));
            previousConsumed = s.blocks;
        }
        if (progress.load(std::memory_order_acquire) >= nextAttach) {
            CHECK(pool.detach(changingId, 1s) == Completion::Complete);
            changing->check(pool, changingId);
            ++dynamicAttachments;
            dynamicBlocks += changing->blocks;
            dynamicSkips += changing->skipped;
            dynamicInitialUnknown += changing->initialUnknown;
            changing = std::make_shared<Checker>(fixture, random(controlRng), true);
            const auto old = changingId;
            changingId = attach(pool, changing);
            CHECK(changingId.slot == old.slot && changingId.ticket != old.ticket);
            CHECK(!pool.consumerStats(old));
            nextAttach = progress.load() + 2048 + random(controlRng) % 8192;
        }
        std::this_thread::sleep_for(50us);
    }
    producer.join();
    waitFor([&] { return fast->observed.load() == total && slow->observed.load() == total; });
    CHECK(pool.stop(1s) == Completion::Complete);
    const auto p = *pool.producerStats();
    CHECK(p.publishedBlocks == total && p.publishedSamples == fixture.samplePrefix(total));
    CHECK(p.droppedIncomingBlocks == 0 && p.droppedIncomingSamples == 0 && p.invalidInputs == 0);
    CHECK(p.railHits == sourceRailHits && p.samplesWithKnownRails == sourceKnownRailComplex);
    changing->check(pool, changingId);
    ++dynamicAttachments;
    dynamicBlocks += changing->blocks;
    dynamicSkips += changing->skipped;
    dynamicInitialUnknown += changing->initialUnknown;
    for (const auto& pair : {std::make_pair(fast, fastId), std::make_pair(slow, slowId)}) {
        pair.first->check(pool, pair.second);
        CHECK(pair.first->blocks + pair.first->skipped == total);
        CHECK(pair.first->complex + pair.first->skippedComplex == p.publishedSamples);
        CHECK(pair.first->initialUnknown == 0);
    }
    CHECK(total < 100000 || (dynamicAttachments > 1 && slow->sleeps > 0 && retunes > 0));
    std::printf("PASS stress seed=0x%" PRIx64 " offered=%" PRIu64 " published=%" PRIu64
                " samples=%" PRIu64 " incoming_drops=%" PRIu64 " retunes=%" PRIu64
                " explicit_boundaries=%" PRIu64 " attachments=%" PRIu64
                " live_snapshots=%" PRIu64 " busy_snapshots=%" PRIu64 "\n",
                seed, total, p.publishedBlocks, p.publishedSamples, p.droppedIncomingBlocks, retunes,
                marks, dynamicAttachments + 2, liveSnapshots, busySnapshots);
    for (const auto& pair : {std::make_pair("fast", fast), std::make_pair("slow", slow)}) {
        const auto& c = *pair.second;
        std::printf("%s processed=%" PRIu64 " skipped=%" PRIu64 " gaps=%" PRIu64
                    " unlocated=%" PRIu64 " reconfigurations=%" PRIu64 " sleeps=%" PRIu64
                    " yields=%" PRIu64 "\n", pair.first, c.blocks, c.skipped, c.gaps,
                    c.unlocatedGaps, c.reconfigurations, c.sleeps, c.yields);
    }
    std::printf("dynamic processed=%" PRIu64 " skipped_after_first=%" PRIu64
                " skipped_before_first=%" PRIu64 "\n", dynamicBlocks, dynamicSkips, dynamicInitialUnknown);
}

}  // namespace test
