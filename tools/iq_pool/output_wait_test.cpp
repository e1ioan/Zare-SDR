// Compare the old 2 ms reader loop and the output-signal loop with three real pool consumers.
#include "consumers/acars_consumer.h"
#include "consumers/dmr_pool_consumer.h"
#include "consumers/vfo_consumer.h"
#include "pool/iq_pool.h"

#include <array>
#include <cassert>
#include <chrono>
#include <cstdio>
#include <thread>

using namespace std::chrono_literals;
using namespace sdr;
using Clock = std::chrono::steady_clock;

struct Measurement {
    unsigned batches = 0, pollWakes = 0, wakes = 0, timeouts = 0;
    double cpuMs = 0;
};

double cpuMs() {
    timespec now{};
    assert(clock_gettime(CLOCK_THREAD_CPUTIME_ID, &now) == 0);
    return now.tv_sec * 1000.0 + now.tv_nsec / 1e6;
}

template<class Reader>
void consume(bool blocking, OutputSignal* signal, const std::atomic<bool>& done,
             Measurement& m, Reader read) {
    const double start = cpuMs();
    for (;;) {
        const auto sequence = signal ? signal->sequence() : 0;
        if (read()) {
            ++m.batches;
            continue;
        }
        if (done.load(std::memory_order_acquire)) break;
        if (!blocking || !signal) {
            std::this_thread::sleep_for(2ms);
            ++m.wakes;
            ++m.pollWakes;
        } else {
            const int result = signal->wait(sequence, 100);
            m.wakes += result == 1;
            m.timeouts += result == 0;
        }
    }
    m.cpuMs = cpuMs() - start;
}

void exercise(bool blocking) {
    constexpr int64_t center = 131625000;
    constexpr uint32_t rate = 1024000, block = 16384, blocks = 300;
    IqPool pool(IqPool::Config::forDepth(rate, block, 150ms));
    auto vfo = std::make_shared<VfoConsumer>(center, 0, VfoSettings{});
    auto acars = std::make_shared<AcarsPoolConsumer>(
        AcarsPoolPlan{"eu", {131525000, 131725000, 131825000, 131850000}, 4}, 16);
    auto dmr = std::make_shared<DmrPoolConsumer>(
        zare::DmrIqSource{"host", "fixture", rate, center, center, {}}, 16);
    auto va = pool.attach(vfo), aa = pool.attach(acars), da = pool.attach(dmr);
    for (const auto& a : {va, aa, da}) assert(a.status == IqPool::AttachStatus::Attached);
    std::atomic<bool> done{false};
    Measurement vm, am, dm;
    std::thread vr([&] {
        VfoPcmBlock out;
        consume(blocking, &vfo->outputSignal(), done, vm, [&] { return vfo->read(0, 1, out); });
    });
    std::thread ar([&] {
        AcarsPoolPcm out;
        consume(blocking, &acars->outputSignal(), done, am, [&] { return acars->read(out); });
    });
    std::thread dr([&] {
        DmrPoolBatch out;
        consume(blocking, &dmr->outputSignal(), done, dm, [&] { return dmr->read(out); });
    });
    const auto start = Clock::now();
    std::array<uint8_t, block * 2> iq;
    iq.fill(127);
    for (unsigned i = 0; i < blocks; ++i) {
        assert(pool.pushCu8(iq.data(), iq.size(), block, {uint64_t(i) * block, rate, center, 0}) ==
               IqPool::Push::Published);
        std::this_thread::sleep_until(start + (i + 1) * 16ms);
    }
    const auto ready = [&] {
        const auto v = pool.consumerStats(va.handle);
        const auto a = acars->progress();
        const auto d = dmr->progress();
        return v && v->blocks == blocks && a && a->sourceThrough == blocks * block &&
               d && d->through == blocks * block;
    };
    while (!ready() && Clock::now() < start + 6s) std::this_thread::sleep_for(1ms);
    assert(ready());
    done.store(true, std::memory_order_release);
    vfo->outputSignal().notify();
    acars->outputSignal().notify();
    dmr->outputSignal().notify();
    vr.join(); ar.join(); dr.join();
    const double seconds = std::chrono::duration<double>(Clock::now() - start).count();
    assert(vm.batches == blocks && am.batches == blocks && dm.batches == blocks);
    assert(!vfo->stats().outputDroppedBlocks && !acars->stats().outputDroppedBlocks &&
           !dmr->stats().overflowBlocks);
    if (blocking) assert(vm.pollWakes == 0 && vm.wakes > 0);
    std::printf("%s duration=%.2fs | VFO %.1f wakes/s %.2f CPUms idlePollWakes/s=%.1f | ACARS %.1f wakes/s %.2f CPUms | "
                "DMR %.1f wakes/s %.2f CPUms | timeouts=%u/%u | all %u blocks each, zero drops\n",
                blocking ? "blocking" : "polling ", seconds,
                vm.wakes / seconds, vm.cpuMs, vm.pollWakes / seconds, am.wakes / seconds, am.cpuMs,
                dm.wakes / seconds, dm.cpuMs, am.timeouts, dm.timeouts, blocks);
}

int main() {
    OutputSignal signal;
    auto before = signal.sequence();
    signal.notify();
    assert(signal.wait(before, 100) == 2);
    assert(signal.wait(signal.sequence(), 1) == 0);
    exercise(false);
    exercise(true);
}
