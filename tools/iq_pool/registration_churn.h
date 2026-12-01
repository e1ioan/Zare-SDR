// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once
#include "../../app/src/main/cpp/pool/iq_pool.h"
#include <atomic>
#include <thread>

namespace sdr {
struct IqPoolTestAccess {
    static unsigned free(IqPool& pool) { return pool.freeSlotsForTest(); }
};
}
namespace registration_test {
class Quiet final : public sdr::IqConsumer {
public:
    sdr::ConsumerSpec spec() const override { return {}; }
    void process(const sdr::cf32*, const sdr::BlockMeta&) override {}
};

// The JNI lifecycle suite and the instrumented native test exercise the same two owners.
inline bool churn(sdr::IqPool& pool, unsigned rounds) {
    using namespace std::chrono_literals;
    std::atomic<unsigned> ready{0};
    std::atomic<bool> healthy{true};
    auto exercise = [&] {
        ++ready;
        while (ready.load() != 2) std::this_thread::yield();
        for (unsigned i = 0; i < rounds; ++i) {
            auto ticket = pool.attach(std::make_shared<Quiet>());
            if (ticket.status != sdr::IqPool::AttachStatus::Attached ||
                pool.detach(ticket.handle, 2s) != sdr::IqPool::Completion::Complete) {
                healthy = false;
                return;
            }
        }
    };
    std::thread a(exercise), b(exercise);
    a.join();
    b.join();
    return healthy.load();
}
}
