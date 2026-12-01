#include "../../native/common/iq_normalization.h"
// A separate baseline copy can define its own normalization namespace.
// A using-directive also works when pragma-once shares the physical header.
namespace wp1_legacy { using namespace ::sdr; }

#define sdr wp1_legacy
#include <am.h>
#undef sdr

#include "../../app/src/main/cpp/consumers/am_consumer.h"
#include "../../app/src/main/cpp/consumers/spectrum_consumer.h"
#include "../../app/src/main/cpp/pool/iq_convert.h"
#include "../../app/src/main/cpp/pool/iq_pool.h"

#include <chrono>
#include <cstdio>
#include <cstring>
#include <thread>
#include <time.h>
#include <vector>

#ifdef WP1_ALLOCATIONS
void startAllocationProbe();
uint64_t stopAllocationProbe();
#endif

namespace {
using namespace sdr;
using namespace std::chrono_literals;
using Clock = std::chrono::steady_clock;

constexpr double pi = 3.14159265358979323846;
constexpr int64_t center = 120910000;
constexpr uint32_t paceBlock = 16384;

#define CHECK(expr) do { if (!(expr)) { \
    std::fprintf(stderr, "%s:%d: %s\n", __FILE__, __LINE__, #expr); std::abort(); \
} } while (false)

template<class F>
void waitFor(F done) {
    const auto end = Clock::now() + 10s;
    while (!done()) {
        CHECK(Clock::now() < end);
        std::this_thread::sleep_for(100us);
    }
}

BlockMeta meta(uint32_t rate, uint64_t first, uint32_t count, uint32_t generation = 1,
               bool discontinuity = false) {
    BlockMeta m;
    static_cast<InputMeta&>(m) = {first, rate, center, generation, discontinuity};
    m.count = count;
    return m;
}

std::vector<cf32> signal(uint32_t rate, size_t count, double offset, double db, double modulation = 0) {
    std::vector<cf32> out(count);
    const double magnitude = std::pow(10.0, db / 20);
    for (size_t i = 0; i < count; ++i) {
        const double phase = 2 * pi * offset * i / rate;
        const double env = magnitude * (1 + modulation * std::sin(2 * pi * 1000 * i / rate));
        out[i] = {float(env * std::cos(phase)), float(env * std::sin(phase))};
    }
    return out;
}

std::vector<uint8_t> cu8(const std::vector<cf32>& input) {
    std::vector<uint8_t> out;
    out.reserve(input.size() * 2);
    for (auto x : input) {
        out.push_back(uint8_t(std::clamp(std::lround(127.5 + 127.5 * x.real()), 0L, 255L)));
        out.push_back(uint8_t(std::clamp(std::lround(127.5 + 127.5 * x.imag()), 0L, 255L)));
    }
    return out;
}

std::vector<uint8_t> cs16(const std::vector<cf32>& input) {
    std::vector<uint8_t> out;
    out.reserve(input.size() * 4);
    for (auto x : input) {
        for (float component : {x.real(), x.imag()}) {
            const auto word = uint16_t(std::clamp(std::lround(32768.0 * component), -32768L, 32767L));
            out.push_back(uint8_t(word));
            out.push_back(uint8_t(word >> 8));
        }
    }
    return out;
}

template<class F>
void fragments(size_t total, bool fragmented, F fn) {
    constexpr std::array<size_t, 7> sizes{1, 313, 3, 2047, 137, 8193, 4160};
    for (size_t pos = 0, n = 0; pos < total; ++n) {
        const auto count = std::min(total - pos, fragmented ? sizes[n % sizes.size()] : paceBlock);
        fn(pos, uint32_t(count));
        pos += count;
    }
}

double amplitude(const std::vector<float>& pcm, size_t first, size_t end, double tone = 1000) {
    CHECK(first < end && end <= pcm.size());
    std::complex<double> sum{};
    for (size_t i = first; i < end; ++i) {
        CHECK(std::isfinite(pcm[i]));
        sum += std::polar(1.0, 2 * pi * tone * i / kAmPcmRate) * double(pcm[i]);
    }
    return 2 * std::abs(sum) / (end - first);
}

size_t firstAudio(const std::vector<float>& pcm) {
    return std::find_if(pcm.begin(), pcm.end(), [](float x) { return std::abs(x) > 1e-5; }) - pcm.begin();
}

size_t settle(const std::vector<float>& pcm) {
    const auto target = amplitude(pcm, pcm.size() - 3200, pcm.size());
    for (size_t end = 640; end + 640 <= pcm.size(); end += 640) {
        if (std::abs(amplitude(pcm, end - 640, end) / target - 1) <= 0.1 &&
            std::abs(amplitude(pcm, end, end + 640) / target - 1) <= 0.1) return end;
    }
    return pcm.size();
}

struct Differential {
    AmConsumer native;
    wp1_legacy::AmDemodulator old;
    std::vector<float> pcm, reference;
    std::array<cf32, kMaxIqComplex> cf{};
    AmPcmBlock last;
    uint64_t source = 0, nextPcm = 0;
    uint32_t rate;
    double offset;
    float lastReferenceLevel = -140;
    int blocks = 0;
    explicit Differential(uint32_t rate, AmSettings settings)
        : native(center + int64_t(settings.offsetHz), 1, settings), old(rate, settings.bandwidthHz),
          rate(rate), offset(settings.offsetHz) {
        old.setAgc(settings.agc);
        old.setSquelch(settings.squelchDbfs);
        old.tune(offset);
        native.reconfigure(meta(rate, 0, 1));
    }

    void feed(const std::vector<uint8_t>& iq, bool split = true) {
        std::vector<float> part;
        fragments(iq.size() / 2, split, [&](size_t pos, uint32_t count) {
            const auto* bytes = iq.data() + 2 * pos;
            old.process(bytes, count * 2, part);
            CHECK(convertCu8(bytes, count * 2, count, cf.data(), cf.size()).valid);
            native.process(cf.data(), meta(rate, source + pos, count));
            AmPcmBlock out;
            CHECK(native.read(1, 1, out) == !part.empty());
            if (part.empty()) return;
            CHECK(out.count == part.size() && out.firstPcm == nextPcm);
            CHECK(out.sourceRate == rate && out.sourceThrough == source + pos + count);
            CHECK(out.squelchOpen == old.squelchOpen());
            lastReferenceLevel = old.levelDbfs();
            CHECK(std::abs(out.levelDbfs - lastReferenceLevel) <= 1e-5);
            CHECK(std::equal(part.begin(), part.end(), out.raw.begin()));
            pcm.insert(pcm.end(), out.raw.begin(), out.raw.begin() + out.count);
            reference.insert(reference.end(), part.begin(), part.end());
            nextPcm += out.count;
            last = out;
            ++blocks;
        });
        source += iq.size() / 2;
    }

    void gap(uint64_t samples) {
        native.gap({1, 1, SampleRange{source, source + samples}, 0, {}, {}, true});
        old.discontinuity();
        old.tune(offset);
        source += samples;
        nextPcm = 0;
        pcm.clear();
        reference.clear();
    }
};

void parity() {
    for (uint32_t rate : {1024000, 2048000}) {
        for (uint32_t width : {6000, 10000, 16000}) {
            constexpr double offset = 200000;
            float centerLevel = 0;
            for (const auto step : {0, -int(width)/2, -int(width)/4, int(width)/4, int(width)/2,
                                    -50000, -25000, 25000, 50000}) {
                Differential d(rate, {offset, width, false, -120});
                d.feed(cu8(signal(rate, rate / 8, offset + step, -20)));
                if (step == 0) centerLevel = d.lastReferenceLevel;
                std::printf("RF rate=%u bw=%u step=%d legacy_dbfs=%.6f native_dbfs=%.6f rel_db=%.6f\n",
                            rate, width, step, d.lastReferenceLevel, d.last.levelDbfs,
                            d.last.levelDbfs - centerLevel);
            }
            Differential audio(rate, {offset, width, true, -120});
            audio.feed(cu8(signal(rate, rate, offset, -40, 0.3)));
            const auto length = audio.pcm.size();
            CHECK(length == 64000 && audio.pcm == audio.reference);
            const auto measured = amplitude(audio.pcm, length - 3200, length);
            const auto old = amplitude(audio.reference, length - 3200, length);
            const auto settled = settle(audio.pcm);
            CHECK(measured > 0.04 && settled < length && settled == settle(audio.reference));
            std::printf("audio rate=%u bw=%u rf_dbfs=-40 legacy_amp=%.8f native_amp=%.8f "
                        "legacy_settle_pcm=%zu native_settle_pcm=%zu\n", rate, width, old, measured,
                        settle(audio.reference), settled);
            audio.gap(123);
            audio.feed(cu8(signal(rate, rate / 8, offset, -40, 0.3)));
            CHECK(audio.last.boundary.gap && audio.last.boundary.gap->unlocated);
            const auto recovery = firstAudio(audio.pcm);
            CHECK(recovery == firstAudio(audio.reference) && recovery >= 3200 && recovery < 3520);
            std::printf("gap rate=%u bw=%u legacy_resume_pcm=%zu native_resume_pcm=%zu pcm_bit_exact=yes\n",
                        rate, width, firstAudio(audio.reference), recovery);
        }
        constexpr double offset = 197125;
        const auto weak = cu8(signal(rate, rate / 6, offset, -70, 0.3));
        const auto unmodulated = cu8(signal(rate, rate / 6, offset, -70));
        CHECK(weak == unmodulated);
        Differential floor(rate, {offset, 10000, true, -120});
        floor.feed(weak);
        std::printf("audio rate=%u rf_dbfs=-70 code_excursion=%.6f CU8 modulation comparison=unmeasurable "
                    "identical_to_unmodulated=yes pcm_bit_exact=yes\n", rate, 127.5 * std::pow(10., -70./20));

        Differential gate(rate, {200000, 10000, false, -30});
        CHECK(!gate.last.squelchOpen);
        for (const auto level : {-40., -30., -25., -40., -60.}) {
            gate.feed(cu8(signal(rate, rate / 4, 200000, level, .3)));
            std::printf("squelch rate=%u input_dbfs=%.1f measured_dbfs=%.6f legacy_open=%d native_open=%d\n",
                        rate, level, gate.last.levelDbfs, gate.old.squelchOpen(), gate.last.squelchOpen);
            if (level == -25.) CHECK(gate.last.squelchOpen);
            if (level <= -40.) CHECK(!gate.last.squelchOpen);
            if (!gate.last.squelchOpen) {
                CHECK(std::all_of(gate.last.playback.begin(), gate.last.playback.begin() + gate.last.count,
                                  [](float x) { return x == 0; }));
            }
        }
    }
}

struct NativeRun {
    std::vector<float> raw, playback;
    SpectrumFrame spectrum;
    SpectrumConsumerStats stats{};
};

NativeRun nativeRun(const std::vector<cf32>& input, uint32_t rate, AmSettings settings,
                    bool fragmented, bool quantize) {
    AmConsumer am(center + int64_t(settings.offsetHz), 1, settings);
    SpectrumConsumer spectrum;
    am.reconfigure(meta(rate, 91, 1));
    spectrum.reconfigure(meta(rate, 91, 1));
    std::array<cf32, kMaxIqComplex> scratch;
    const auto bytes = quantize ? cs16(input) : std::vector<uint8_t>{};
    NativeRun result;
    fragments(input.size(), fragmented, [&](size_t pos, uint32_t count) {
        const auto* iq = input.data() + pos;
        if (quantize) {
            CHECK(convertCs16(bytes.data() + 4 * pos, count * 4, count, scratch.data(), scratch.size()).valid);
            iq = scratch.data();
        }
        auto m = meta(rate, 91 + pos, count);
        spectrum.process(iq, m);
        am.process(iq, m);
        AmPcmBlock pcm;
        if (!am.read(1, 1, pcm)) return;
        CHECK(pcm.sourceAnchor == 91 && pcm.firstPcm == result.raw.size());
        CHECK(pcm.sourceThrough == m.first + m.count && pcm.sourceRate == rate);
        result.raw.insert(result.raw.end(), pcm.raw.begin(), pcm.raw.begin() + pcm.count);
        result.playback.insert(result.playback.end(), pcm.playback.begin(), pcm.playback.begin() + pcm.count);
    });
    CHECK(spectrum.readLatest(1, 0, result.spectrum));
    result.stats = spectrum.stats();
    CHECK(result.raw.size() == input.size() * kAmPcmRate / rate);
    CHECK(am.stats().outputDroppedPcm == 0);
    return result;
}

void cs16AndWeak() {
    for (uint32_t rate : {2000000, 5120000}) {
        const size_t count = rate / 7 + 13;
        const auto input = signal(rate, count, 300000, -20, 0.3);
        const auto a = nativeRun(input, rate, {300000, 10000, false, -120}, false, true);
        const auto b = nativeRun(input, rate, {300000, 10000, false, -120}, true, true);
        CHECK(a.raw == b.raw && a.playback == b.playback && a.raw == a.playback);
        CHECK(a.spectrum.dbfs == b.spectrum.dbfs && a.spectrum.source.end == b.spectrum.source.end);
        CHECK(a.stats.windowsComputed == b.stats.windowsComputed &&
              a.stats.windowsThrottled == b.stats.windowsThrottled && a.stats.windowsThrottled > 0);
        const auto audio = amplitude(a.raw, a.raw.size() - 3200, a.raw.size());
        CHECK(std::abs(audio - 0.06) < .004);
        std::printf("CS16 AM rate=%u input_complex=%zu pcm=%zu 1k_amp=%.8f fragmented=bit_exact\n",
                    rate, count, a.raw.size(), audio);

        const auto alias = nativeRun(signal(rate, count, 556000, -20, .3), rate,
                                     {300000, 10000, false, -120}, true, false);
        const auto aliasAmp = amplitude(alias.raw, alias.raw.size() - 3200, alias.raw.size());
        CHECK(aliasAmp < .00005);
        std::printf("CF32 alias rejection rate=%u RF_delta_hz=256000 1k_amp=%.9f\n", rate, aliasAmp);

        const int toneBin = 289;
        const auto tone = signal(rate, count, rate * toneBin / double(FFT_SIZE), -20);
        const auto s = nativeRun(tone, rate, {}, true, true);
        const auto& f = s.spectrum;
        const auto bin = std::max_element(f.dbfs.begin(), f.dbfs.end()) - f.dbfs.begin();
        CHECK(bin == FFT_SIZE / 2 + toneBin && std::abs(f.dbfs[bin] + 20) <= .5);
        CHECK(f.centerHz == center && f.sampleRate == rate && f.generation == 1 &&
              f.source.end - f.source.first == FFT_SIZE + 7 * FFT_HOP && f.windows == 8);
        CHECK(f.effectiveAverages > 7 && f.effectiveAverages < 8);
        std::printf("CS16 spectrum rate=%u peak_dbfs=%.6f bin=%td windows=%u effective=%.6f "
                    "source=[%llu,%llu) computed=%llu throttled=%llu\n",
                    rate, f.dbfs[bin], bin, f.windows, f.effectiveAverages,
                    (unsigned long long)f.source.first, (unsigned long long)f.source.end,
                    (unsigned long long)s.stats.windowsComputed, (unsigned long long)s.stats.windowsThrottled);
    }
    for (uint32_t rate : {1024000, 2048000}) {
        const auto weak = nativeRun(signal(rate, rate, 200000, -70, .3), rate,
                                    {200000, 10000, true, -120}, true, false);
        const auto amp = amplitude(weak.raw, weak.raw.size() - 3200, weak.raw.size());
        CHECK(std::abs(amp - .0948683) < .007);
        const auto tone = cu8(signal(rate, 9216, rate * 293 / double(FFT_SIZE), -20));
        std::vector<cf32> normalized(9216);
        CHECK(convertCu8(tone.data(), tone.size(), 9216, normalized.data(), normalized.size()).valid);
        SpectrumConsumer spectrum;
        spectrum.reconfigure(meta(rate, 0, 9216));
        spectrum.process(normalized.data(), meta(rate, 0, 9216));
        SpectrumFrame frame;
        CHECK(spectrum.readLatest(1, 0, frame));
        std::array<float, FFT_SIZE> legacy;
        const auto effective = welchSpectrum(tone.data(), 9216, legacy.data());
        const auto peak = FFT_SIZE / 2 + 293;
        CHECK(std::abs(frame.dbfs[peak] + 20) <= .5);
        CHECK(std::abs(frame.dbfs[peak] - legacy[peak]) < 1e-5 &&
              std::abs(frame.effectiveAverages - effective) < 1e-12);
        std::printf("CF32 weak rate=%u rf_dbfs=-70 1k_amp=%.8f; CU8 spectrum peak_dbfs=%.6f "
                    "legacy_dbfs=%.6f effective=%.6f\n", rate, amp, frame.dbfs[peak], legacy[peak], effective);
    }
}

void offsetOnlyRetune() {
    constexpr uint32_t rate = 2000000, count = 4032;
    constexpr uint32_t warmBlocks = 100, retuneBlocks = 20;
    AmConsumer am(center + 300000, 1, {300000, 10000, false, -120});
    std::array<cf32, count> samples;
    auto m = meta(rate, 0, count);
    am.reconfigure(m);

    const auto feed = [&](uint64_t revision) {
        for (uint32_t i = 0; i < count; ++i) {
            const double time = double(m.first + i) / rate;
            const auto carrier = [time](double offset, double tone) {
                return std::polar(float(.12 * (1 + .3 * std::sin(2 * pi * tone * time))),
                                  float(std::remainder(2 * pi * offset * time, 2 * pi)));
            };
            samples[i] = carrier(300000, 1000) + carrier(320000, 1500);
        }
        am.process(samples.data(), m);
        AmPcmBlock out;
        CHECK(am.read(1, revision, out));
        CHECK(out.generation == 1 && out.centerHz == center && out.revision == revision);
        CHECK(out.sourceAnchor == 0 && out.firstPcm == m.first * kAmPcmRate / rate);
        m.first += count;
        CHECK(out.sourceThrough == m.first);
        CHECK(out.firstPcm + out.count == m.first * kAmPcmRate / rate);
        return out;
    };

    std::vector<float> before, after;
    for (uint32_t i = 0; i < warmBlocks; ++i) {
        const auto out = feed(1);
        before.insert(before.end(), out.playback.begin(), out.playback.begin() + out.count);
    }
    constexpr size_t toneWindow = 256; // 4 ms holds whole cycles of both tones
    const auto beforeTone = amplitude(before, before.size() - toneWindow, before.size());
    CHECK(beforeTone > .06);
    CHECK(amplitude(before, before.size() - toneWindow, before.size(), 1500) < .005);

    const auto epoch = am.epoch();
    const auto revision = am.configure(1, {320000, 10000, false, -120});
    CHECK(revision == 2);
    for (uint32_t i = 0; i < retuneBlocks; ++i) {
        const auto out = feed(revision);
        CHECK(out.boundary.epoch == epoch && !out.boundary.gap);
        after.insert(after.end(), out.playback.begin(), out.playback.begin() + out.count);
    }
    size_t quiet = 0, maxQuiet = 0;
    for (float value : after) {
        quiet = std::abs(value) < .001f ? quiet + 1 : 0;
        maxQuiet = std::max(maxQuiet, quiet);
    }
    CHECK(maxQuiet <= count * kAmPcmRate / rate);
    const size_t settledStart = 6 * kAmPcmRate / 1000;
    const auto destination = amplitude(after, settledStart, settledStart + toneWindow, 1500);
    const auto previous = amplitude(after, settledStart, settledStart + toneWindow);
    CHECK(destination > .8 * beforeTone && previous < .2 * destination);
    CHECK(amplitude(after, after.size() - toneWindow, after.size(), 1500) > .8 * beforeTone);
    CHECK(am.epoch() == epoch && am.stats().gaps == 0);
    std::printf("offset-only rate=%u block=%u old_1k_amp=%.6f destination_1k5_amp=%.6f "
                "previous_1k_amp=%.6f window_ms=6-10 max_quiet_pcm=%zu epoch_preserved=yes clock_contiguous=yes\n",
                rate, count, beforeTone, destination, previous, maxQuiet);
}

void lifecycle() {
    constexpr uint32_t rate = 1024000;
    AmConsumer am(center + 300000, 1, {300000, 10000, false, -120});
    SpectrumConsumer spectrum;
    const auto data = signal(rate, paceBlock, 300000, -20, 0.3);
    AmPcmBlock pcm;
    SpectrumFrame frame;
    const auto feed = [&](uint32_t inputRate, uint64_t first, uint32_t count, uint32_t generation = 1) {
        const auto m = meta(inputRate, first, count, generation);
        am.process(data.data(), m);
        spectrum.process(data.data(), m);
    };
    const auto configure = [&](const BlockMeta& m) {
        am.reconfigure(m);
        spectrum.reconfigure(m);
    };
    configure(meta(rate, 0, paceBlock, 1, true));
    feed(rate, 0, paceBlock);
    CHECK(am.read(1, 1, pcm) && pcm.firstPcm == 0 && pcm.count == 1024 &&
          pcm.boundary.gap && pcm.boundary.gap->unlocated);
    CHECK(spectrum.readLatest(1, 0, frame) && frame.boundary.gap && frame.boundary.gap->unlocated);
    const auto firstEpoch = am.epoch();
    const auto small = am.configure(1, {302000, 10000, false, -120});
    CHECK(small == 2 && am.configure(1, {302000, 0, false, -120}) == 0);
    feed(rate, paceBlock, paceBlock);
    CHECK(am.read(1, small, pcm) && pcm.firstPcm == 1024 && am.epoch() == firstEpoch);

    const auto jump = am.configure(1, {320000, 16000, true, -45});
    CHECK(jump == 3);
    feed(rate, 2 * paceBlock, paceBlock);
    CHECK(am.read(1, jump, pcm) && pcm.firstPcm == 0 && am.epoch() != firstEpoch);
    CHECK(pcm.sourceAnchor == 2 * paceBlock);
    CHECK(std::all_of(pcm.raw.begin(), pcm.raw.begin() + pcm.count, [](float x) { return x == 0; }));

    const IqGap unknown{1, 1, {}, 2, {}, {}, true};
    am.gap(unknown);
    spectrum.gap(unknown);
    feed(rate, 100000, 4);
    const IqGap known{1, 1, SampleRange{100004, 100123}, 0, {}, {}, false};
    am.gap(known);
    spectrum.gap(known);
    CHECK(!spectrum.readLatest(1, 0, frame) && !am.read(1, jump, pcm));
    feed(rate, 100123, paceBlock);
    CHECK(spectrum.readLatest(1, 0, frame) && frame.source.first == 100123 &&
          frame.boundary.gap && frame.boundary.gap->missing->first == 100004 &&
          frame.boundary.gap->unlocated);
    CHECK(am.read(1, jump, pcm) && pcm.sourceAnchor == 100123 &&
          pcm.boundary.gap && pcm.boundary.gap->unlocated);
    CHECK(am.stats().poolSkippedBlocks == 2 && spectrum.stats().poolSkippedBlocks == 2);

    CHECK(frame.boundary.unlocatedGapCount == 2 && frame.boundary.gapCount == 3);
    configure(meta(2000000, 42, paceBlock, 2));
    feed(2000000, 42, paceBlock, 2);
    CHECK(!am.read(2, 0, pcm) && am.stats().unconfiguredInputBlocks == 1);
    CHECK(!spectrum.readLatest(1, 0, frame));
    CHECK(spectrum.readLatest(2, 0, frame) && frame.source.first == 42);
    const auto retuned = am.configure(2, {300000, 10000, false, -120});
    CHECK(retuned == 4 && am.configure(1, {}) == 0);
    feed(2000000, 42 + paceBlock, paceBlock, 2);
    CHECK(!am.read(1, 0, pcm));
    CHECK(am.read(2, retuned, pcm) && pcm.sourceAnchor == 42 + paceBlock &&
          pcm.firstPcm == 0 && pcm.sourceRate == 2000000);

    configure(meta(960000, 0, paceBlock, 3));
    CHECK(am.configure(3, {}) == 5);
    feed(960000, 0, paceBlock, 3);
    CHECK(!am.read(3, 0, pcm) && am.stats().unsupportedRateBlocks == 1);
    configure(meta(rate, 0, paceBlock, 4));
    // A channel centered on Nyquist extends beyond the available IQ span.
    CHECK(am.configure(4, {rate / 2.0}) == 6);
    feed(rate, 0, paceBlock, 4);
    CHECK(!am.read(4, 0, pcm) && am.stats().outOfSpanBlocks == 1);

    CHECK(am.configure(4, {300000}) == 7);
    for (uint32_t n = 1; n <= 11; ++n) feed(rate, n * paceBlock, paceBlock, 4);
    const auto dropped = am.stats();
    CHECK(dropped.outputDroppedBlocks == 3 && dropped.outputDroppedPcm == 3 * 1024);
    for (uint32_t n = 0; n < kAmQueueBlocks; ++n) {
        CHECK(am.read(4, 7, pcm) && pcm.firstPcm == n * 1024);
    }
    CHECK(!am.read(4, 7, pcm));
    feed(rate, 12 * paceBlock, paceBlock, 4);
    CHECK(am.read(4, 7, pcm) && pcm.firstPcm == 11 * 1024);
    CHECK(spectrum.readLatest(4, 0, frame));
    CHECK(!spectrum.readLatest(4, frame.sequence, frame));

    feed(rate, 13 * paceBlock, paceBlock, 4);
    const auto agcOnly = am.configure(4, {300000, 10000, false, -120});
    CHECK(agcOnly == 8);
    const auto sameEpoch = am.epoch();
    feed(rate, 14 * paceBlock, paceBlock, 4);
    CHECK(am.read(4, agcOnly, pcm) && pcm.firstPcm == 13 * 1024 && am.epoch() == sameEpoch);
    CHECK(am.stats().staleOutputBlocks >= 1);
    std::puts("PASS boundaries, explicit unknown/known gaps, generation/config guards, digital slew/snap, output lag");
}

// A producer pause alone lets consumers drain. Hold both at a published
// anchor until its catch-up burst lands to exercise the full retention bound.
class PausedConsumer final : public IqConsumer {
public:
    explicit PausedConsumer(IqConsumer& consumer) : consumer_(consumer) {}
    ConsumerSpec spec() const override { return consumer_.spec(); }
    void reconfigure(const BlockMeta& meta) override { consumer_.reconfigure(meta); }
    void process(const cf32* samples, const BlockMeta& meta) override {
        if (hold.load(std::memory_order_acquire)) {
            entered.store(true, std::memory_order_release);
            waitFor([&] { return !hold.load(std::memory_order_acquire); });
        }
        consumer_.process(samples, meta);
    }
    void gap(const IqGap& gap) override {
        lastGap = gap;
        consumer_.gap(gap);
    }

    std::atomic<bool> hold{false}, entered{false};
    std::optional<IqGap> lastGap; // read on the test owner after join
private:
    IqConsumer& consumer_;
};

void timedPoolPauses(uint32_t rate, uint32_t block, uint32_t expectedDepth) {
    const auto config = IqPool::Config::forDepth(rate, block, 150ms);
    CHECK(config.retainedBlocks == expectedDepth && config.maxComplex == block);
    CHECK(config.slots == config.retainedBlocks + config.maxConsumers + 1);
    IqPool pool(config);
    AmConsumer am(center + 300000, 1, {300000, 10000, false, -120}, config.slots);
    SpectrumConsumer spectrum;
    auto gatedAm = std::make_shared<PausedConsumer>(am);
    auto gatedSpectrum = std::make_shared<PausedConsumer>(spectrum);
    const auto a = pool.attach(gatedAm);
    const auto s = pool.attach(gatedSpectrum);
    CHECK(a.status == IqPool::AttachStatus::Attached && s.status == IqPool::AttachStatus::Attached);
    const auto iq = cs16(signal(rate, block, 300000, -20, .3));
    const auto period = std::chrono::nanoseconds(uint64_t(block) * 1000000000 / rate);
    using Ms = std::chrono::duration<double, std::milli>;
    std::printf("depth rate=%u block_complex=%u history_blocks=%u slots=%u protected_ms=%.3f\n",
                rate, block, config.retainedBlocks, config.slots,
                1000.0 * config.retainedBlocks * block / rate);

    uint64_t offered = 0, pcmRead = 0, nextPcm = 0, epoch = 0;
    const auto offer = [&] {
        CHECK(pool.pushCs16(iq.data(), iq.size(), block, {offered * block, rate, center, 1, false})
              == IqPool::Push::Published);
        ++offered;
    };
    const auto drained = [&](IqPool::Handle handle) {
        const auto stats = pool.consumerStats(handle);
        return stats && stats->blocks + stats->skippedBlocks == offered;
    };
    const auto drain = [&] {
        waitFor([&] { return drained(a.handle) && drained(s.handle); });
        AmPcmBlock pcm;
        while (am.read(1, 1, pcm)) {
            if (pcm.boundary.epoch != epoch) {
                epoch = pcm.boundary.epoch;
                nextPcm = 0;
            }
            CHECK(pcm.firstPcm == nextPcm);
            nextPcm += pcm.count;
            pcmRead += pcm.count;
        }
    };
    const auto pace = [&] {
        for (int i = 0; i < 8; ++i) {
            std::this_thread::sleep_for(period);
            offer();
            drain();
        }
    };
    const auto holdAtAnchor = [&] {
        for (const auto& gate : {gatedAm, gatedSpectrum}) {
            gate->entered.store(false, std::memory_order_relaxed);
            gate->hold.store(true, std::memory_order_release);
        }
        offer();
        waitFor([&] { return gatedAm->entered.load() && gatedSpectrum->entered.load(); });
    };
    const auto resume = [&] {
        gatedAm->hold.store(false, std::memory_order_release);
        gatedSpectrum->hold.store(false, std::memory_order_release);
        drain();
    };

    for (uint32_t pause : {20, 50, 100}) {
        pace();
        holdAtAnchor();
        const uint64_t divisor = uint64_t(block) * 1000;
        const auto burst = (uint64_t(rate) * pause + divisor - 1) / divisor;
        CHECK(burst + 1 <= config.retainedBlocks);
        const auto begin = Clock::now();
        std::this_thread::sleep_for(std::chrono::milliseconds(pause));
        const auto elapsed = Ms(Clock::now() - begin).count();
        for (uint64_t i = 0; i < burst; ++i) offer();
        resume();
        const auto as = *pool.consumerStats(a.handle);
        const auto ss = *pool.consumerStats(s.handle);
        const auto audio = am.stats();
        std::printf("pause rate=%u nominal_ms=%u observed_ms=%.3f catchup=%llu am_skips=%llu "
                    "spectrum_skips=%llu pcm_drop_samples=%llu pcm_read=%llu\n",
                    rate, pause, elapsed, (unsigned long long)burst,
                    (unsigned long long)as.skippedBlocks, (unsigned long long)ss.skippedBlocks,
                    (unsigned long long)audio.outputDroppedPcm, (unsigned long long)pcmRead);
        CHECK(elapsed >= pause);
        CHECK(as.skippedBlocks == 0 && ss.skippedBlocks == 0 && as.gaps == 0 && ss.gaps == 0);
        CHECK(pool.producerStats()->droppedIncomingBlocks == 0);
        CHECK(audio.outputDroppedBlocks == 0 && audio.outputDroppedPcm == 0);
        CHECK(pcmRead == offered * block * kAmPcmRate / rate);
    }

    // Force eviction even with lease reserves. The pool's established
    // recovery policy jumps to the newest publication after a cursor is lost.
    holdAtAnchor();
    const uint64_t firstMissing = offered * block;
    const uint64_t burst = config.slots + 1;
    const auto overDepth = period * burst;
    std::this_thread::sleep_for(overDepth);
    for (uint64_t i = 0; i < burst; ++i) offer();
    resume();
    pace();
    CHECK(pool.stop(2s) == IqPool::Completion::Complete);

    const uint64_t skipped = burst - 1;
    CHECK(pool.producerStats()->droppedIncomingBlocks == 0);
    CHECK(am.stats().outputDroppedBlocks == 0 && am.stats().outputDroppedPcm == 0);
    for (const auto& consumer : {a.handle, s.handle}) {
        const auto stats = *pool.consumerStats(consumer);
        CHECK(stats.skippedBlocks == skipped && stats.knownSkippedSamples == skipped * block);
        CHECK(stats.knownMissingSamples == skipped * block && stats.gaps == 1);
        CHECK(stats.blocks + stats.skippedBlocks == offered && stats.callbackFailures == 0);
    }
    CHECK(am.stats().poolSkippedBlocks == skipped && spectrum.stats().poolSkippedBlocks == skipped);
    for (const auto& gate : {gatedAm, gatedSpectrum}) {
        CHECK(gate->lastGap && gate->lastGap->missing && !gate->lastGap->unlocated);
        CHECK(gate->lastGap->missing->first == firstMissing);
        CHECK(gate->lastGap->missing->end == firstMissing + skipped * block);
        CHECK(gate->lastGap->skippedBlocks == skipped && gate->lastGap->skippedSamples == skipped * block);
        CHECK(gate->lastGap->incomingDroppedBlocks == 0);
    }
    std::printf("over-depth rate=%u pause_ms=%.3f catchup=%llu skips_each=%llu "
                "missing_complex_each=%llu incoming_drops=0 pcm_drops=0\n",
                rate, Ms(overDepth).count(), (unsigned long long)burst,
                (unsigned long long)skipped, (unsigned long long)(skipped * block));
}

void timeDepth() {
    for (const auto depth : {0ms, -1ms, std::chrono::milliseconds::max()}) {
        bool rejected = false;
        try {
            (void)IqPool::Config::forDepth(2000000, 4032, depth);
        } catch (const std::invalid_argument&) {
            rejected = true;
        }
        CHECK(rejected);
    }
    CHECK(IqPool::Config::forDepth(5120000, 4032, 150ms).slots == 198);
    timedPoolPauses(1024000, 16384, 10);
    timedPoolPauses(2048000, 16384, 19);
    timedPoolPauses(2000000, 4032, 75);
    timedPoolPauses(5120000, 16384, 47);
    std::puts("PASS WP1 timed depth");
}

uint64_t cpuNs(clockid_t id) {
    timespec ts{};
    CHECK(clock_gettime(id, &ts) == 0);
    return uint64_t(ts.tv_sec) * 1000000000 + ts.tv_nsec;
}

void poolRun(uint32_t rate, bool paced, bool allocations = false,
             uint32_t pacedBlock = paceBlock, uint32_t seconds = 2) {
    constexpr uint32_t fastTestBlock = 2048;
    const uint32_t block = paced ? pacedBlock : fastTestBlock;
    const auto config = paced || allocations ? IqPool::Config::forDepth(rate, block, 150ms)
                                              : IqPool::Config{};
    IqPool pool(config);
    auto am = std::make_shared<AmConsumer>(center + 300000, 1, AmSettings{300000, 10000, false, -120},
                                          paced || allocations ? config.slots : kAmQueueBlocks);
    auto spectrum = std::make_shared<SpectrumConsumer>();
    const auto amId = pool.attach(am);
    const auto spectrumId = pool.attach(spectrum);
    CHECK(amId.status == IqPool::AttachStatus::Attached && spectrumId.status == IqPool::AttachStatus::Attached);
    const auto iq = cs16(signal(rate, block, 300000, -20, .3));
    std::atomic<bool> ready{false}, done{false};
    std::atomic<uint32_t> readGeneration{1};
    std::atomic<uint64_t> audioBlocksRead{0};
    uint64_t pcmRead = 0, framesRead = 0;
    std::thread reader([&] {
        uint64_t sequence = 0;
        SpectrumFrame frame;
        AmPcmBlock pcm;
        ready.store(true);
        for (;;) {
            const bool finishing = done.load();
            const auto generation = readGeneration.load();
            while (am->read(generation, 1, pcm)) {
                CHECK(pcm.generation == generation && pcm.count <= kAmPcmMax);
                pcmRead += pcm.count;
                audioBlocksRead.fetch_add(1);
            }
            if (spectrum->readLatest(generation, sequence, frame)) {
                CHECK(frame.generation == generation && frame.windows == 8);
                sequence = frame.sequence;
                ++framesRead;
            }
            if (finishing) break;
            std::this_thread::sleep_for(100us);
        }
    });
    waitFor([&] { return ready.load(); });
    const uint64_t blocks = paced ? uint64_t(rate) * seconds / block : 240;
    const auto begin = Clock::now();
    const auto cpuBegin = cpuNs(CLOCK_PROCESS_CPUTIME_ID);
#ifdef WP1_ALLOCATIONS
    if (allocations) startAllocationProbe();
#endif
    const auto blockPeriod = std::chrono::nanoseconds(uint64_t(block) * 1000000000 / rate);
    auto previousPush = begin;
    Clock::duration maxLate{}, maxPublishGap{};
    uint64_t lateByBlock = 0, publishStalls = 0;
    uint64_t first = 300;
    uint32_t generation = 1;
    for (uint64_t n = 0; n < blocks; ++n) {
        if (paced) {
            const auto ns = std::chrono::nanoseconds(n * block * 1000000000 / rate);
            const auto deadline = begin + ns;
            std::this_thread::sleep_until(deadline);
            const auto pushStart = Clock::now();
            const auto late = pushStart - deadline;
            maxLate = std::max(maxLate, late);
            lateByBlock += late >= blockPeriod;
            if (n) {
                const auto gap = pushStart - previousPush;
                maxPublishGap = std::max(maxPublishGap, gap);
                publishStalls += gap >= 2 * blockPeriod;
            }
            previousPush = pushStart;
        } else if (n == blocks / 2) {
            generation = 2;
            readGeneration.store(generation);
            first = 500;
            CHECK(am->configure(generation, {300000, 10000, false, -120}) != 0);
        } else if (n && n % 17 == 0) {
            CHECK(am->configure(generation, {300000, n % 2 ? 6000u : 10000u, false, -120}) != 0);
        }
        const InputMeta m{first, rate, center, generation, !paced && n == 70};
        CHECK(pool.pushCs16(iq.data(), iq.size(), block, m) == IqPool::Push::Published);
        first += block;
        if (!paced) {
            waitFor([&] {
                const auto a = pool.consumerStats(amId.handle);
                const auto s = pool.consumerStats(spectrumId.handle);
                return a && s && a->blocks == n + 1 && s->blocks == n + 1 &&
                       audioBlocksRead.load() == n + 1;
            });
        }
    }
    // Give the last paced block one full interval, then let both workers catch up.
    if (paced) std::this_thread::sleep_until(begin + std::chrono::nanoseconds(blocks * block * 1000000000 / rate));
    waitFor([&] {
        const auto a = pool.consumerStats(amId.handle);
        const auto s = pool.consumerStats(spectrumId.handle);
        return a && s && a->blocks + a->skippedBlocks >= blocks &&
               s->blocks + s->skippedBlocks >= blocks;
    });
#ifdef WP1_ALLOCATIONS
    if (allocations) CHECK(stopAllocationProbe() == 0);
#endif
    const auto processCpu = cpuNs(CLOCK_PROCESS_CPUTIME_ID) - cpuBegin;
    const auto elapsed = std::chrono::duration<double>(Clock::now() - begin).count();
    CHECK(pool.stop(2s) == IqPool::Completion::Complete);
    done.store(true);
    reader.join();
    const auto a = *pool.consumerStats(amId.handle);
    const auto s = *pool.consumerStats(spectrumId.handle);
    const auto ao = am->stats();
    const auto so = spectrum->stats();
    const auto p = *pool.producerStats();
    const double amCpu = *a.workerCpuNs / 1e9;
    const double spectrumCpu = *s.workerCpuNs / 1e9;
    const double amInput = double(a.samples) / rate;
    const double spectrumInput = double(s.samples) / rate;
    std::printf("pool rate=%u paced=%d input_s=%.6f elapsed_s=%.6f process_cpu_s=%.6f "
                "am_worker_cpu_s=%.6f spectrum_worker_cpu_s=%.6f am_cpu_per_input=%.6f "
                "spectrum_cpu_per_input=%.6f am_max_lease_ms=%.6f spectrum_max_lease_ms=%.6f "
                "am_skips=%llu spectrum_skips=%llu incoming_drops=%llu output_pcm_drops=%llu "
                "spectrum_busy=%llu throttled_windows=%llu pcm_read=%llu frames_read=%llu\n",
                rate, paced, double(blocks * block) / rate, elapsed, processCpu / 1e9,
                amCpu, spectrumCpu, amCpu / amInput, spectrumCpu / spectrumInput,
                a.maxLeaseNs / 1e6, s.maxLeaseNs / 1e6,
                (unsigned long long)a.skippedBlocks, (unsigned long long)s.skippedBlocks,
                (unsigned long long)p.droppedIncomingBlocks, (unsigned long long)ao.outputDroppedPcm,
                (unsigned long long)so.publicationBusy, (unsigned long long)so.windowsThrottled,
                (unsigned long long)pcmRead, (unsigned long long)framesRead);
    if (paced) {
        using Ms = std::chrono::duration<double, std::milli>;
        std::printf("pacing block_complex=%u blocks=%llu period_ms=%.6f "
                    "late_by_block=%llu max_start_late_ms=%.6f "
                    "publish_stalls_ge_two_periods=%llu max_publish_gap_ms=%.6f\n",
                    block, (unsigned long long)blocks, Ms(blockPeriod).count(),
                    (unsigned long long)lateByBlock, Ms(maxLate).count(),
                    (unsigned long long)publishStalls, Ms(maxPublishGap).count());
    }
    std::printf("drops incoming_blocks=%llu incoming_complex=%llu pcm_blocks=%llu pcm_samples=%llu "
                "am_unconfigured_blocks=%llu\n",
                (unsigned long long)p.droppedIncomingBlocks, (unsigned long long)p.droppedIncomingSamples,
                (unsigned long long)ao.outputDroppedBlocks, (unsigned long long)ao.outputDroppedPcm,
                (unsigned long long)ao.unconfiguredInputBlocks);
    CHECK(a.callbackFailures == 0 && s.callbackFailures == 0 && p.droppedIncomingBlocks == 0);
    CHECK(ao.outputDroppedBlocks == 0 && ao.unconfiguredInputBlocks == 0);
    CHECK(a.workerCpuNs && s.workerCpuNs && framesRead > 0 && pcmRead > 0);
    CHECK(ao.poolSkippedBlocks == a.skippedBlocks && so.poolSkippedBlocks == s.skippedBlocks);
    if (paced && a.skippedBlocks == 0) {
        CHECK(ao.pcmProduced == blocks * block * kAmPcmRate / rate && pcmRead == ao.pcmProduced);
    }
    if (!paced) {
        CHECK(a.skippedBlocks == 0 && s.skippedBlocks == 0 && ao.unlocatedGaps == 1);
        std::puts("PASS real pool concurrent readers, settings, generation, explicit gap and stop");
    }
}

}  // namespace

int main(int argc, char** argv) {
    std::setvbuf(stdout, nullptr, _IOLBF, 0);
    if (argc == 2 && std::strcmp(argv[1], "--paced") == 0) {
        for (uint32_t rate : {1024000, 2048000, 2000000, 5120000}) poolRun(rate, true);
    } else if (argc == 2 && std::strcmp(argv[1], "--paced-rsp") == 0) {
        poolRun(2000000, true, false, 4032, 10);
    } else if (argc == 2 && std::strcmp(argv[1], "--depth") == 0) {
        timeDepth();
    } else if (argc == 2 && std::strcmp(argv[1], "--retune") == 0) {
        offsetOnlyRetune();
    } else if (argc == 2 && std::strcmp(argv[1], "--allocations") == 0) {
        poolRun(2000000, false, true);
        std::puts("PASS zero steady-state allocations");
    } else {
        CHECK(argc == 1);
        parity();
        cs16AndWeak();
        lifecycle();
        offsetOnlyRetune();
        timeDepth();
        poolRun(2000000, false);
        std::puts("PASS WP1 native DSP");
    }
}
