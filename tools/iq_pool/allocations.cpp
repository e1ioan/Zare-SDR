#include "test_support.h"

#include <cerrno>
#include <new>

#ifdef SDR_AIS_ALLOCATIONS
#include "consumers/ais_pool_consumer.h"
#endif

#ifdef SDR_DMR_ALLOCATIONS
#include "consumers/dmr_pool_consumer.h"
#endif

#ifdef SDR_RS41_ALLOCATIONS
#include "consumers/rs41_pool_consumer.h"
#endif
#ifdef SDR_ISM_ALLOCATIONS
#include "consumers/ism_pool_consumer.h"
#endif

#ifdef SDR_ADSB_ALLOCATIONS
#include "consumers/adsb_pool_consumer.h"
#endif

// Host-only allocator interposition for glibc. Forward without dlsym or allocation
// so the counting window also sees calls made by the linked C++ runtime.
#if !defined(__GLIBC__)
#error This standalone allocation probe requires a glibc host
#endif
extern "C" {
void* __libc_malloc(size_t) noexcept;
void* __libc_calloc(size_t, size_t) noexcept;
void* __libc_realloc(void*, size_t) noexcept;
void* __libc_memalign(size_t, size_t) noexcept;
}

namespace {
std::atomic<bool> armed{false};
std::atomic<uint64_t> calls{0};

void record() noexcept {
    if (armed.load(std::memory_order_relaxed)) {
        calls.fetch_add(1, std::memory_order_relaxed);
    }
}
}

extern "C" void* malloc(size_t size) noexcept {
    record();
    return __libc_malloc(size);
}
extern "C" void* calloc(size_t count, size_t size) noexcept {
    record();
    return __libc_calloc(count, size);
}
extern "C" void* realloc(void* pointer, size_t size) noexcept {
    record();
    return __libc_realloc(pointer, size);
}
extern "C" void* aligned_alloc(size_t alignment, size_t size) noexcept {
    record();
    return __libc_memalign(alignment, size);
}
extern "C" void* memalign(size_t alignment, size_t size) noexcept {
    record();
    return __libc_memalign(alignment, size);
}
extern "C" int posix_memalign(void** out, size_t alignment, size_t size) noexcept {
    if (alignment < sizeof(void*) || alignment % sizeof(void*) || (alignment & (alignment - 1))) {
        return EINVAL;
    }
    record();
    auto* result = __libc_memalign(alignment, size);
    if (!result) {
        return ENOMEM;
    }
    *out = result;
    return 0;
}

namespace {

using namespace test;

struct CountingConsumer : IqConsumer {
    ConsumerSpec spec() const override { return {}; }

    void process(const cf32*, const BlockMeta&) override {
        if (seen.load() == 1) {
            auto* probe = ::operator new(32);
            ::operator delete(probe);
        }
        seen.fetch_add(1);
    }

    std::atomic<uint64_t> seen{0};
};

}  // namespace

int main() {
    IqPool pool;
    auto consumer = std::make_shared<CountingConsumer>();
    const auto id = attach(pool, consumer);
    CHECK(push(pool, input(0)) == Push::Published);
    waitFor([&] { return consumer->seen.load() == 1; });

    armed.store(true);
    auto* probe = std::malloc(32);
    CHECK(probe);
    std::free(probe);
    CHECK(calls.load() == 1);
    CHECK(push(pool, input(1)) == Push::Published);
    waitFor([&] { return consumer->seen.load() == 2; });
    CHECK(calls.load() == 2);
    calls.store(0);

    constexpr uint64_t blocks = 20000;
    for (uint64_t n = 0; n < blocks; ++n) {
        const auto meta = input(2 + n + n / 257, n / 127, n % 137 == 0);
        if (n / 127 % 2) {
            const uint8_t raw[]{0, 128, 255, 127};
            CHECK(pool.pushCs16(raw, sizeof(raw), 1, meta) == Push::Published);
        } else {
            CHECK(push(pool, meta) == Push::Published);
        }
        waitFor([&] {
            const auto stats = pool.consumerStats(id);
            return stats && stats->blocks == n + 3;
        });
    }
    armed.store(false);
    CHECK(calls.load() == 0);
    CHECK(pool.stop(1s) == Completion::Complete);
#ifdef SDR_DMR_ALLOCATIONS
    for (int rate : {1024000, 2000000, 5120000}) {
        IqPool dmrPool;
        auto dmr = std::make_shared<DmrPoolConsumer>(
            zare::DmrIqSource{"alloc", "probe", rate, 433000000, 433100000, {}}, 2);
        const auto route = attach(dmrPool, dmr);
        std::array<uint8_t, 4096 * 4> cs16{};
        DmrPoolBatch batch;
        armed.store(true);
        for (uint64_t n = 0; n < 512; ++n) {
            const InputMeta meta{n * 4096, uint32_t(rate), 433000000,
                                 uint32_t(n), n % 113 == 0};
            CHECK(dmrPool.pushCs16(cs16.data(), cs16.size(), 4096, meta) == Push::Published);
            waitFor([&] { return dmr->read(batch); });
            CHECK(batch.input.first == meta.first);
        }
        armed.store(false);
        CHECK(calls.load() == 0);
        CHECK(dmrPool.detach(route, 1s) == Completion::Complete);
        std::printf("PASS DMR allocations: %d samples/s, 512 pool leases, 0 allocations\n", rate);
    }
#endif
#ifdef SDR_AIS_ALLOCATIONS
    for (uint32_t rate : {1024000U, 2048000U}) {
        constexpr int64_t center = 162000000;
        IqPool aisPool;
        auto ais = std::make_shared<AisPoolConsumer>(rate, center, 2);
        const auto route = attach(aisPool, ais);
        std::array<uint8_t, 4096 * 4> cs16{};
        AisPoolBatch batch;
        armed.store(true);
        for (uint64_t n = 0; n < 512; ++n) {
            const InputMeta meta{n * 4096, rate, center, uint32_t(n), n % 113 == 0};
            CHECK(aisPool.pushCs16(cs16.data(), cs16.size(), 4096, meta) == Push::Published);
            waitFor([&] { return ais->read(batch); });
            CHECK(batch.input.first == meta.first);
        }
        armed.store(false);
        CHECK(calls.load() == 0);
        CHECK(aisPool.detach(route, 1s) == Completion::Complete);
        std::printf("PASS AIS allocations: %u samples/s, 512 pool leases, 0 allocations\n", rate);
    }
#endif
#ifdef SDR_RS41_ALLOCATIONS
    for (uint32_t rate : {1024000U, 2048000U}) {
        constexpr int64_t center = 402000000;
        IqPool rs41Pool;
        auto rs41 = std::make_shared<Rs41PoolConsumer>(rate, center, 2);
        const auto route = attach(rs41Pool, rs41);
        std::array<uint8_t, 4096 * 4> cs16{};
        Rs41PoolBatch batch;
        armed.store(true);
        for (uint64_t n = 0; n < 512; ++n) {
            const InputMeta meta{n * 4096, rate, center, uint32_t(n), n % 113 == 0};
            CHECK(rs41Pool.pushCs16(cs16.data(), cs16.size(), 4096, meta) == Push::Published);
            waitFor([&] { return rs41->read(batch); });
            CHECK(batch.input.first == meta.first);
        }
        armed.store(false);
        CHECK(calls.load() == 0);
        CHECK(rs41Pool.detach(route, 1s) == Completion::Complete);
        std::printf("PASS RS41 allocations: %u samples/s, 512 pool leases, 0 allocations\n", rate);
    }
#endif
#ifdef SDR_ISM_ALLOCATIONS
    for (uint32_t rate : {1024000U, 2048000U}) {
        constexpr int64_t center = 433920000;
        IqPool ismPool;
        auto ism = std::make_shared<IsmPoolConsumer>(rate, center, 2);
        const auto route = attach(ismPool, ism);
        std::array<uint8_t, 4096 * 4> cs16{};
        // A half-block carrier followed by silence exercises populated pulse copies.
        for (size_t complex = 0; complex < 2048; ++complex)
            cs16[4 * complex + 1] = 64;
        IsmPoolBatch batch;
        armed.store(true);
        for (uint64_t n = 0; n < 512; ++n) {
            const InputMeta meta{n * 4096, rate, center, uint32_t(n), n % 113 == 0};
            CHECK(ismPool.pushCs16(cs16.data(), cs16.size(), 4096, meta) == Push::Published);
            waitFor([&] { return ism->read(batch); });
            CHECK(batch.input.first == meta.first);
        }
        armed.store(false);
        CHECK(calls.load() == 0);
        CHECK(ism->stats().pulseEvents > 0);
        CHECK(ismPool.detach(route, 1s) == Completion::Complete);
        std::printf("PASS ISM allocations: %u samples/s, 512 pool leases, 0 allocations\n", rate);
    }
#endif
#ifdef SDR_ADSB_ALLOCATIONS
    for (uint32_t rate : {2000000U, 2048000U, 5120000U}) {
        constexpr int64_t center = 1090000000;
        IqPool adsbPool;
        auto adsb = std::make_shared<AdsbPoolConsumer>(rate, center, 2);
        const auto route = attach(adsbPool, adsb);
        std::array<uint8_t, 4096 * 4> samples{};
        AdsbPoolBatch batch;
        armed.store(true);
        for (uint64_t n = 0; n < 512; ++n) {
            const InputMeta meta{n * 4096, rate, center, uint32_t(n), n % 113 == 0};
            if (n % 2)
                CHECK(adsbPool.pushCs16(samples.data(), samples.size(), 4096, meta) == Push::Published);
            else
                CHECK(adsbPool.pushCu8(samples.data(), 4096 * 2, 4096, meta) == Push::Published);
            waitFor([&] { return adsb->read(batch); });
            CHECK(batch.input.first == meta.first);
        }
        armed.store(false);
        CHECK(calls.load() == 0);
        CHECK(adsbPool.detach(route, 1s) == Completion::Complete);
        std::printf("PASS ADS-B allocations: %u samples/s, 512 pool leases, 0 allocations\n", rate);
    }
#endif
    std::printf("PASS allocations: %llu steady-state pushes and callbacks, 0 allocation calls;"
                " producer malloc and worker operator new positive controls observed\n",
                static_cast<unsigned long long>(blocks));
}
