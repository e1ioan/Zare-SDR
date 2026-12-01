// SPDX-License-Identifier: GPL-3.0-or-later
// Build separately against each tree. Measure one VFO, including its queues and filters.
#include "consumers/vfo_consumer.h"
#include <array>
#include <cassert>
#include <cstdio>
#include <cstdlib>
#include <memory>
#include <new>
#include <time.h>

namespace {
bool counting = false;
size_t bytes = 0, allocations = 0;
uint64_t cpu() {
    timespec t{};
    clock_gettime(CLOCK_THREAD_CPUTIME_ID, &t);
    return uint64_t(t.tv_sec) * 1000000000 + t.tv_nsec;
}
}
void* operator new(size_t size) {
    if (counting) { bytes += size; ++allocations; }
    if (void* p = std::malloc(size)) return p;
    throw std::bad_alloc();
}
void* operator new[](size_t n) { return ::operator new(n); }
void operator delete(void* p) noexcept { std::free(p); }
void operator delete[](void* p) noexcept { std::free(p); }
void operator delete(void* p, size_t) noexcept { std::free(p); }
void operator delete[](void* p, size_t) noexcept { std::free(p); }

int main(int argc, char** argv) {
    using namespace sdr;
    constexpr unsigned block = 4032, repeat = 512;
    constexpr int64_t center = 100000000;
    std::array<cf32,block> input;
    uint32_t x = 7123;
    for (auto& sample : input) {
        x = x * 1664525U + 1013904223U;
        sample = {float(x & 0xffff)/65536.f - .5f, float(x >> 16)/65536.f - .5f};
    }
    puts("rate,construction_cpu_ns,construction_bytes,cpu_seconds_per_input_second,steady_allocations,output_drops");
    for (int i = 1; i < argc; ++i) {
        unsigned rate = unsigned(std::stoul(argv[i]));
        VfoPcmBlock pcm;
        VfoSettings settings{VfoMode::Nfm,0,12500,false,-120};
        bytes = allocations = 0;
        counting = true;
        const auto begin = cpu();
#ifdef BASELINE_VFO
        auto vfo = std::make_unique<VfoConsumer>(center,0,settings,8);
#else
        auto vfo = std::make_unique<VfoConsumer>(center,0,settings,8,rate);
#endif
        const auto ctor = cpu()-begin, allocated = bytes;
        counting = false;
        unsigned long long at = 0;
        auto feed = [&] {
            vfo->process(input.data(), {{at,rate,center,0,false},block,IqFormat::CF32_LE});
            at += block;
            assert(vfo->read(0,1,pcm) && pcm.count);
        };
        for (int j = 0; j < 4; ++j) feed();
        allocations = 0;
        counting = true;
        const auto start = cpu();
        for (unsigned j = 0; j < repeat; ++j) feed();
        const auto elapsed = cpu()-start;
        counting = false;
        const auto drops = vfo->stats().outputDroppedBlocks;
        assert(!allocations && !drops);
        std::printf("%u,%llu,%zu,%.6f,%zu,%llu\n",rate,(unsigned long long)ctor,allocated,
                    elapsed*1.e-9*rate/(repeat*block),allocations,(unsigned long long)drops);
    }
}
