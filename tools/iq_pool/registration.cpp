// SPDX-License-Identifier: GPL-3.0-or-later
#include "test_support.h"
#include "registration_churn.h"
using namespace test;
using namespace registration_test;
static void runStop() {
    IqPool pool;
    const unsigned slots = IqPoolTestAccess::free(pool);
    std::atomic<unsigned> owners{0};
    std::atomic<uint64_t> published{0};
    std::atomic<bool> release{false};
    std::thread publisher([&] {
        for (uint64_t tick = 0;; ++tick) {
            const auto result = push(pool, input(tick));
            if (result == Push::Stopped) break;
            CHECK(result == Push::Published);
            ++published;
            if ((tick & 31) == 0) std::this_thread::yield();
        }
    });
    auto owner = [&] {
        auto handle = attach(pool, std::make_shared<Quiet>());
        ++owners;
        waitFor([&]{ return release.load(); });
        for (;;) {
            // Stop may already have joined this worker. A same-ticket detach is idempotent.
            CHECK(pool.detach(handle, 3s) == Completion::Complete);
            auto next = pool.attach(std::make_shared<Quiet>());
            if (next.status == IqPool::AttachStatus::Stopped) break;
            CHECK(next.status == IqPool::AttachStatus::Attached);
            handle = next.handle;
        }
    };
    std::thread a(owner), b(owner);
    waitFor([&]{return owners.load() == 2 && published.load() >= 32;});
    auto before = std::chrono::steady_clock::now();
    release = true;
    CHECK(pool.stop(3s) == Completion::Complete);
    a.join(); b.join(); publisher.join();
    CHECK(std::chrono::steady_clock::now() - before < 5s);
    CHECK(IqPoolTestAccess::free(pool) == slots);
    CHECK(pool.attach(std::make_shared<Quiet>()).status == IqPool::AttachStatus::Stopped);
    CHECK(pool.detach({0,0}, 1s) == Completion::InvalidHandle);
    CHECK(pool.producerStats()->publishedBlocks == published.load());
}
int main() {
    IqPool pool;
    const auto slots = IqPoolTestAccess::free(pool);
    CHECK(churn(pool, 256));
    CHECK(IqPoolTestAccess::free(pool) == slots);
    for (unsigned i = 0; i < 64; ++i) runStop();
    std::puts("PASS 512 two-owner attach/detach pairs; 64 concurrent Stop/publish rounds; all workers joined and no residual registrations");
}
