// SPDX-License-Identifier: GPL-3.0-or-later
#include "../../native/common/complex_rate_converter.h"
#include "../../native/common/iq_normalization.h"
#include <cassert>
#include <chrono>
#include <complex>
#include <cstdlib>
#include <iomanip>
#include <iostream>
#include <new>
#include <random>
#include <string>
#include <time.h>

using namespace sdr::rate_conversion;
using Complex = std::complex<float>;
namespace {
bool probing = false;
size_t allocations = 0;
constexpr long double pi = 3.141592653589793238462643383279502884L;
__extension__ using Wide = unsigned __int128;
uint64_t nanos() {
    timespec time{};
    clock_gettime(CLOCK_THREAD_CPUTIME_ID, &time);
    return uint64_t(time.tv_sec) * 1000000000 + time.tv_nsec;
}
void require(bool value) { if (!value) std::abort(); }
std::vector<Complex> signal(uint32_t count, uint32_t rate) {
    std::vector<Complex> data(count);
    for (uint32_t n = 0; n < count; ++n) {
        const double offset = 100000;
        const auto rf = std::polar(.7, double(2 * pi) * (offset + 3500) * n / rate);
        const auto mixer = std::polar(1.0, -double(2 * pi) * offset * n / rate);
        data[n] = Complex(rf * mixer);
    }
    return data;
}
template<class C> void scheduleAndResponse(const char* name, Specification spec) {
    Plan<C> plan(spec);
    const auto values = signal(32768, spec.inputRate);
    auto stream = [&](const std::vector<size_t>& widths) {
        Converter<std::complex<C>, C> converter(plan);
        std::vector<std::complex<C>> out;
        out.reserve(values.size());
        size_t block = 0;
        for (size_t first = 0; first < values.size();) {
            const auto end = std::min(values.size(), first + widths[block++ % widths.size()]);
            for (; first < end; ++first) {
                std::complex<C> sample;
                if (converter.push(std::complex<C>(values[first]), sample)) {
                    const Wide k = out.size() + 1;
                    const Wide product = k * spec.inputRate;
                    const uint64_t emitting = uint64_t(
                        (product + (spec.grid == Grid::Ceil ? spec.outputRate - 1 : 0)) /
                        spec.outputRate) - 1;
                    require(emitting == first);
                    out.push_back(sample);
                }
            }
        }
        require(out.size() == plan.outputsThrough(values.size()));
        return out;
    };
    const auto reference = stream({16384});
    for (const auto& widths : {std::vector<size_t>{1}, {37}, {4096}, {1,37,4096,16384}})
        require(reference == stream(widths));

    // A direct long-double FIR evaluation of an infinite complex tone is an
    // independent transfer-function/phase oracle, without a streaming ring.
    const long double omega = 2 * pi * 3500 / spec.inputRate;
    for (size_t k = 0; k < reference.size(); ++k) {
        const Wide product = Wide(k + 1) * spec.inputRate;
        const uint64_t emitting = uint64_t(
            (product + (spec.grid == Grid::Ceil ? spec.outputRate - 1 : 0)) /
            spec.outputRate) - 1;
        const uint32_t remainder = uint32_t((Wide(k + 1) * plan.period()) % plan.phases());
        const uint32_t phase = spec.grid == Grid::Floor ? remainder
            : (plan.phases() - remainder) % plan.phases();
        if (emitting < spec.length) continue;
        std::complex<long double> expected{};
        long double norm = 0;
        const auto* taps = plan.coefficients(phase);
        for (uint32_t tap = 0; tap < spec.length; ++tap) {
            const uint32_t age = spec.order == Order::NewestFirst ? tap : spec.length - 1 - tap;
            expected += std::polar(.7L, omega * (emitting - age)) * (long double)taps[tap];
            norm += std::abs((long double)taps[tap]);
        }
        // Includes the Float encoding of the source tone, even for Double FIR.
        const long double bound = (sizeof(C) == 4 ? 2e-6L : 2e-7L) * norm;
        require(std::abs(std::complex<long double>(reference[k]) - expected) < bound);
    }
    for (uint64_t n : {uint64_t(0), uint64_t(1), uint64_t(1000000001), uint64_t(INT64_MAX)}) {
        const Wide p = Wide(n) * spec.outputRate;
        const uint64_t expected = uint64_t((p + (spec.grid == Grid::Floor ? spec.outputRate - 1 : 0)) / spec.inputRate);
        require(plan.outputsThrough(n) == expected);
    }
    for (uint64_t k : {uint64_t(0), uint64_t(173), uint64_t(1000000001)}) {
        const uint64_t origin = (1ULL << 43) + 19;
        const auto p = plan.position(origin, k, false);
        require(bool(p));
        const Wide num = Wide(k + 1) * spec.inputRate - spec.outputRate;
        require(p->sample - origin == num / spec.outputRate);
        require(Wide(p->numerator) * spec.outputRate == (num % spec.outputRate) * p->denominator);
        const auto centre = plan.position(origin, k, true);
        if (num / spec.outputRate < (spec.length - 1) / 2) require(!centre);
        else require(centre->sample + (spec.length - 1) / 2 == p->sample &&
                     centre->numerator == p->numerator);
    }
    bool overflow = false;
    try { plan.position(INT64_MAX, 1000, false); } catch (const std::overflow_error&) { overflow = true; }
    require(overflow);
    Converter<std::complex<C>, C> reset(plan);
    std::vector<std::complex<C>> first;
    for (auto x : values) {
        std::complex<C> out;
        if (reset.push(std::complex<C>(x), out)) first.push_back(out);
    }
    reset.reset();
    size_t at = 0;
    for (auto x : values) {
        std::complex<C> out;
        if (reset.push(std::complex<C>(x), out)) require(out == first[at++]);
    }

    const double pass = spec.cutoffHz * (spec.window == Window::Blackman ? .9 : .7);
    auto gain = [&](double hz) {
        double maximum = 0;
        for (uint32_t p = 0; p < plan.phases(); ++p) {
            std::complex<long double> sum{};
            for (uint32_t k = 0; k < spec.length; ++k)
                sum += (long double)plan.coefficients(p)[k] * std::polar(1.0L, -2 * pi * hz * k / spec.inputRate);
            maximum = std::max(maximum, double(std::abs(sum)));
        }
        return 20 * std::log10(std::max(maximum, 1e-20));
    };
    require(std::abs(gain(0)) < .00001 && gain(spec.outputRate / 2.0) < -30);
    std::cout << "response," << name << ',' << spec.inputRate << ',' << spec.outputRate
              << ',' << plan.phases() << ',' << spec.length << ',' << gain(pass)
              << ',' << gain(spec.cutoffHz) << ',' << gain(spec.outputRate / 2.0)
              << ',' << gain(std::min(spec.inputRate / 2.0, double(spec.outputRate))) << '\n';
}
void malformed() {
    auto valid = coarse256(2000000, Grid::Floor);
    unsigned rejected = 0;
    for (unsigned mode = 0; mode < 10; ++mode) {
        auto bad = valid;
        switch (mode) {
            case 0: bad.inputRate = 0; break;
            case 1: bad.outputRate = 0; break;
            case 2: bad.outputRate = bad.inputRate + 1; break;
            case 3: bad.length = 4099; break;
            case 4: bad.length = 376; break;
            case 5: bad.cutoffHz = NAN; break;
            case 6: bad.cutoffHz = 128000; break;
            case 7: bad.inputRate = 2400001; break;
            case 8: bad.grid = static_cast<Grid>(33); break;
            case 9: bad.cutoffHz = 1e-300; break;
        }
        try { Plan<float> plan(bad); } catch (const std::invalid_argument&) { ++rejected; }
    }
    require(rejected == 10);
    bool zero = false;
    try { blackman(1024000, 0, 193, 100000); } catch (const std::invalid_argument&) { zero = true; }
    require(zero);
}
void encodings() {
    for (uint32_t rate : {1024000,2048000,2000000,5120000,2400000}) {
        Converter<Complex> encoded(coarse256(rate, Grid::Floor)), direct(coarse256(rate, Grid::Floor));
        for (int n = 0; n < 65536; ++n) {
            const uint8_t raw = uint8_t(n);
            const auto expected = sdr::iq_input::cu8(raw);
            Complex a,b;
            const bool ready = encoded.push({sdr::iq_input::cu8(raw), expected}, a);
            require(ready == direct.push({expected, expected}, b));
            if (ready) require(a == b);
        }
        encoded.reset(); direct.reset();
        for (int n = -32768; n < 32768; ++n) {
            const auto expected = float(n) / 32768;
            Complex a{},b{};
            const bool ready = encoded.push({sdr::iq_input::cs16(int16_t(n)), expected}, a);
            require(ready == direct.push({expected, expected}, b));
            if (ready) require(a == b);
        }
        encoded.reset();
        Complex small{};
        for (int n = 0; n < 10000; ++n) encoded.push({1e-9f,0}, small);
        require(std::abs(small.real() - 1e-9f) < 1e-14f);
    }
}
volatile double sink = 0;
template<class C> void measure(const char* name, Specification spec) {
    const auto begin = nanos();
    Converter<std::complex<C>,C> converter(spec);
    const auto construction = nanos() - begin;
    const auto values = signal(16384, spec.inputRate);
    std::complex<C> output;
    for (int i = 0; i < 32768; ++i) converter.push(std::complex<C>(values[i % values.size()]), output);
    const auto before = allocations;
    probing = true;
    const auto start = nanos();
    uint64_t worst = 0;
    for (int block = 0; block < 32; ++block) {
        const auto tick = nanos();
        for (auto x : values) if (converter.push(std::complex<C>(x), output)) sink += output.real();
        worst = std::max(worst, nanos() - tick);
    }
    const auto elapsed = nanos() - start;
    probing = false;
    require(allocations == before);
    std::cout << "metric," << name << ',' << spec.inputRate << ',' << spec.outputRate
              << ',' << construction << ',' << converter.stateBytes()
              << ',' << converter.plan().coefficientBytes()
              << ',' << elapsed / 1e9 / (32.0 * values.size() / spec.inputRate) << ',' << worst
              << ',' << (spec.length - 1) / 2 << ",0\n";
}
void performance() {
    std::cout << "metric,profile,input,output,plan_cpu_ns,state_bytes,coeff_bytes,cpu_per_input_s,worst_block_ns,delay_source_samples,steady_allocations\n";
    for (uint32_t rate : {1024000,2048000,2000000,5120000,2400000}) {
        measure<float>("blackman-floor",coarse256(rate,Grid::Floor));
        measure<float>("blackman-ceil",coarse256(rate,Grid::Ceil));
        if (rate == 1024000 || rate == 2048000) {
            measure<double>("ais-coarse",hamming(rate,128000,32*(rate/128000)+1,48000));
            measure<double>("rs41-coarse",hamming(rate,64000,32*(rate/64000)+1,12000));
            measure<double>("ism-coarse",hamming(rate,256000,16*(rate/256000)+1,100000));
        }
    }
    measure<double>("ais-post-rational",hamming(256000,128000,65,48000));
    measure<double>("rs41-post-rational",hamming(256000,64000,129,12000));
    measure<double>("ais-channel",hamming(128000,32000,129,12000));
    measure<float>("dmr-intermediate",blackman(256000,64000,129,12000));
    measure<float>("dmr-channel",blackman(64000,64000,129,6500));
}

}
void* operator new(std::size_t n) { if (probing) ++allocations; if (auto p = std::malloc(n)) return p; throw std::bad_alloc(); }
void* operator new[](std::size_t n) { return ::operator new(n); }
void operator delete(void* p) noexcept { std::free(p); }
void operator delete[](void* p) noexcept { std::free(p); }
void operator delete(void* p,std::size_t) noexcept { std::free(p); }
void operator delete[](void* p,std::size_t) noexcept { std::free(p); }

int main(int argc,char** argv) {
    if (argc > 1 && std::string(argv[1]) == "--benchmark") { performance(); return 0; }
    std::cout << "kind,profile,input,output,phases,taps,pass_db,cutoff_db,alias_edge_db,next_alias_db\n";
    malformed();
    for (uint32_t rate : {1024000,2048000,2000000,5120000,2400000}) {
        scheduleAndResponse<float>("blackman-floor", coarse256(rate, Grid::Floor));
        scheduleAndResponse<float>("blackman-ceil", coarse256(rate, Grid::Ceil));
        scheduleAndResponse<double>("hamming-ais", hamming(rate,128000,32*(rate/128000)+1,48000));
        scheduleAndResponse<double>("hamming-rs41", hamming(rate,64000,32*(rate/64000)+1,12000));
        scheduleAndResponse<double>("hamming-ism", hamming(rate,256000,16*(rate/256000)+1,100000));
    }
    scheduleAndResponse<double>("ais-post-rational",hamming(256000,128000,65,48000));
    scheduleAndResponse<double>("ais-channel",hamming(128000,32000,129,12000));
    scheduleAndResponse<double>("rs41-post-rational",hamming(256000,64000,129,12000));
    scheduleAndResponse<float>("dmr-intermediate",blackman(256000,64000,129,12000));
    scheduleAndResponse<float>("dmr-channel",blackman(64000,64000,129,6500));
    encodings();
    std::cout << "PASS exact schedules, all split patterns, reset/gap origins, mathematical tone response, delay, overflow, malformed plans, normalized encoding equivalence and low-level Float precision\n";
}
