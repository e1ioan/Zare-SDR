#include "../../native/common/iq_normalization.h"
// A separate baseline copy can define its own normalization namespace.
// A using-directive also works when pragma-once shares the physical header.
namespace wp3_legacy { using namespace ::sdr; }

#if defined(__GNUC__) && !defined(__clang__)
// The pinned NFM oracle declares a filter output without initializing it.
#pragma GCC diagnostic ignored "-Wmaybe-uninitialized"
#endif
#define sdr wp3_legacy
#include <fm_receiver.h>
#undef sdr

#include "../../app/src/main/cpp/consumers/spectrum_consumer.h"
#include "../../app/src/main/cpp/consumers/vfo_consumer.h"
#include "../../app/src/main/cpp/pool/iq_pool.h"
#include "../../app/src/main/cpp/pool/iq_convert.h"
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <thread>
#include <variant>

#ifdef WP3_ALLOCATIONS
void startAllocationProbe();
uint64_t stopAllocationProbe();
#endif

namespace {
using namespace sdr;
using namespace std::chrono_literals;
constexpr int64_t kCenter = 145000000;
constexpr double kOffset = 200000;
constexpr double kTau = 6.2831853071795864769;
constexpr uint32_t kPacket = 4032;

#define CHECK(x) do { if (!(x)) { std::fprintf(stderr, "%s:%d: %s\n", __FILE__, __LINE__, #x); std::abort(); } } while (false)

template<class F>
void waitFor(F ready) {
    const auto deadline = std::chrono::steady_clock::now() + 10s;
    while (!ready()) {
        CHECK(std::chrono::steady_clock::now() < deadline);
        std::this_thread::sleep_for(50us);
    }
}

int side(VfoMode mode) { return mode == VfoMode::Usb ? 1 : -1; }
const char* name(VfoMode mode) {
    switch (mode) {
        case VfoMode::Nfm: return "NFM";
        case VfoMode::Wfm: return "WFM";
        case VfoMode::Usb: return "USB";
        case VfoMode::Lsb: return "LSB";
        case VfoMode::Am: return "AM";
    }
    std::abort();
}

std::vector<uint8_t> fixture(uint32_t rate, VfoSettings settings, size_t count,
                             bool cs16, bool envelopeSteps, bool image = false) {
    std::vector<uint8_t> wire(count * (cs16 ? 4 : 2));
    for (size_t i = 0; i < count; ++i) {
        const double t = double(i) / rate;
        const double amplitude = envelopeSteps && (t < .06 || t >= .20) ? .0025 : .30;
        const auto phase = kTau * settings.offsetHz * t +
            (settings.mode == VfoMode::Nfm ? .5 * std::sin(kTau * 1000 * t)
                                         : (image ? -1 : 1) * side(settings.mode) * kTau * 1000 * t);
        const double components[]{amplitude * std::cos(phase), amplitude * std::sin(phase)};
        for (size_t lane = 0; lane < 2; ++lane) {
            if (cs16) {
                const auto word = uint16_t(int16_t(std::lround(32768.0 * components[lane])));
                wire[4*i + 2*lane] = uint8_t(word);
                wire[4*i + 2*lane + 1] = uint8_t(word >> 8);
            } else {
                wire[2*i + lane] = uint8_t(std::lround(127.5 + 127.5 * components[lane]));
            }
        }
    }
    return wire;
}

double tone(const std::vector<float>& pcm) {
    const size_t length = 2560;
    CHECK(pcm.size() >= length);
    std::complex<double> sum{};
    for (size_t i = 0; i < length; ++i)
        sum += double(pcm[pcm.size() - length + i]) * std::polar(1.0, kTau * 1000 * i / kVfoPcmRate);
    return 2 * std::abs(sum) / length;
}

struct Capture {
    std::vector<float> raw, playback;
    unsigned open = 0, closed = 0;
    size_t playbackDifferences = 0;
};

Capture replay(uint32_t rate, VfoSettings settings, const std::vector<uint8_t>& wire,
               bool cs16, bool fragmented, bool compareLegacy) {
    IqPool pool;
    const auto vfo = std::make_shared<VfoConsumer>(kCenter + int64_t(settings.offsetHz), 1, settings);
    const auto a = pool.attach(vfo);
    CHECK(a.status == IqPool::AttachStatus::Attached && vfo->spec().outputRate == kVfoPcmRate);
    using Old = std::variant<std::monostate, wp3_legacy::NfmDemodulator, wp3_legacy::AmDemodulator>;
    Old old;
    if (compareLegacy) {
        CHECK(!cs16);
        if (settings.mode == VfoMode::Nfm) old.emplace<1>(rate, settings.bandwidthHz);
        else {
            auto& ssb = old.emplace<2>(rate, settings.bandwidthHz, side(settings.mode));
            ssb.setAgc(settings.agc);
        }
        std::visit([&](auto& d) {
            if constexpr (!std::is_same_v<std::decay_t<decltype(d)>, std::monostate>) {
                d.setSquelch(settings.squelchDbfs);
                d.tune(settings.offsetHz);
            }
        }, old);
    }
    constexpr uint32_t chunks[]{17, 4032, 511, 16384, 2047, 89};
    const auto bytesPerComplex = cs16 ? 4u : 2u;
    const size_t total = wire.size() / bytesPerComplex;
    uint64_t blocks = 0, epoch = 0;
    std::vector<float> legacy, legacyPlayback;
    Capture result;
    for (size_t first = 0; first < total;) {
        const auto request = fragmented ? chunks[blocks % std::size(chunks)] : 16384;
        const auto count = uint32_t(std::min<size_t>(total - first, request));
        const auto* input = wire.data() + first * bytesPerComplex;
        const auto byteCount = count * bytesPerComplex;
        const InputMeta meta{first, rate, kCenter, 1, false};
        const auto status = cs16 ? pool.pushCs16(input, byteCount, count, meta)
                                 : pool.pushCu8(input, byteCount, count, meta);
        CHECK(status == IqPool::Push::Published);
        ++blocks;
        waitFor([&] {
            const auto stats = pool.consumerStats(a.handle);
            return stats && stats->blocks == blocks;
        });
        const auto pcmEnd = (first + count) * kVfoPcmRate / rate;
        const auto expected = pcmEnd - result.raw.size();
        if (compareLegacy) {
            std::visit([&](auto& d) {
                if constexpr (!std::is_same_v<std::decay_t<decltype(d)>, std::monostate>) {
                    d.process(input, byteCount, legacy);
                    CHECK(legacy.size() == expected);
                    legacyPlayback = legacy;
                    d.applyPlaybackSquelch(legacyPlayback);
                }
            }, old);
        }
        VfoPcmBlock out;
        CHECK(vfo->read(1, 1, out) == (expected != 0));
        if (expected) {
            if (!epoch) epoch = out.boundary.epoch;
            CHECK(epoch != 0 && out.boundary.epoch == epoch && !out.boundary.gap);
            CHECK(out.count == expected && out.firstPcm == result.raw.size());
            CHECK(out.sourceAnchor == 0 && out.sourceThrough == first + count);
            CHECK(out.revision == 1 && out.generation == 1 && out.sourceRate == rate && out.centerHz == kCenter);
            if (compareLegacy) {
                CHECK(std::memcmp(legacy.data(), out.raw.data(), out.count * sizeof(float)) == 0);
                std::visit([&](auto& d) {
                    if constexpr (!std::is_same_v<std::decay_t<decltype(d)>, std::monostate>) {
                        CHECK(out.squelchOpen == d.squelchOpen());
                        CHECK(out.levelDbfs == d.levelDbfs());
                    }
                }, old);
                for (size_t i = 0; i < out.count; ++i)
                    result.playbackDifferences += out.playback[i] != legacyPlayback[i];
            }
            result.raw.insert(result.raw.end(), out.raw.begin(), out.raw.begin() + out.count);
            result.playback.insert(result.playback.end(), out.playback.begin(), out.playback.begin() + out.count);
            out.squelchOpen ? ++result.open : ++result.closed;
        }
        first += count;
    }
    CHECK(result.raw.size() == total * kVfoPcmRate / rate);
    CHECK(vfo->stats().outputDroppedBlocks == 0 && vfo->stats().poolSkippedBlocks == 0);
    CHECK(pool.stop(2s) == IqPool::Completion::Complete);
    return result;
}

[[maybe_unused]] void parity() {
    for (auto rate : {1024000u, 2048000u}) {
        for (auto mode : {VfoMode::Nfm, VfoMode::Usb, VfoMode::Lsb}) {
            const auto widths = mode == VfoMode::Nfm ? std::vector<uint32_t>{12500, 25000}
                                                     : std::vector<uint32_t>{2400, 2800, 3200};
            for (size_t i = 0; i < widths.size(); ++i) {
                const VfoSettings settings{mode, kOffset, widths[i], i % 2 == 0, -35};
                const auto input = fixture(rate, settings, rate * 43 / 100 + 11, false, true);
                const auto r = replay(rate, settings, input, false, true, true);
                CHECK(r.open && r.closed);
                CHECK(r.raw != r.playback);
                if (i == 0) {
                    const auto whole = replay(rate, settings, input, false, false, false);
                    CHECK(whole.raw == r.raw && whole.playback == r.playback);
                }
                std::printf("CU8 %s rate=%u width=%u offset=%.0f agc=%d pcm=%zu max_abs=0 "
                            "raw_bit_exact=1 open_blocks=%u closed_blocks=%u playback_transition_diff=%zu\n",
                            name(mode), rate, widths[i], kOffset, settings.agc, r.raw.size(),
                            r.open, r.closed, r.playbackDifferences);
            }
        }
    }
}

[[maybe_unused]] void nativeRates() {
    for (auto rate : {2000000u, 5120000u}) {
        for (auto mode : {VfoMode::Nfm, VfoMode::Usb, VfoMode::Lsb}) {
            const auto widths = mode == VfoMode::Nfm ? std::vector<uint32_t>{12500, 25000}
                                                     : std::vector<uint32_t>{2800};
            for (auto width : widths) {
                const VfoSettings settings{mode, 300000, width, false, -120};
                const auto count = rate / 8 + 77;
                const auto input = fixture(rate, settings, count, true, false);
                const auto got = replay(rate, settings, input, true, true, false);
                const auto whole = replay(rate, settings, input, true, false, false);
                CHECK(got.raw == whole.raw && got.raw == got.playback);
                const auto level = tone(got.raw);
                double imageDb = 0;
                if (mode == VfoMode::Nfm) {
                    const auto expected = width == 12500 ? .20 : .10;
                    CHECK(std::abs(level - expected) < .012);
                } else {
                    const auto image = fixture(rate, settings, count, true, false, true);
                    const auto reject = tone(replay(rate, settings, image, true, true, false).raw);
                    imageDb = 20 * std::log10(level / std::max(1e-10, reject));
                    CHECK(level > .55 && level < .65 && imageDb > 35);
                }
                std::printf("CS16 %s rate=%u width=%u input=%u pcm=%zu tone=%.8f image_rejection_db=%.3f "
                            "fragmented_exact=1\n", name(mode), rate, width, count, got.raw.size(), level, imageDb);
            }
        }
    }
}

[[maybe_unused]] void transitionParity() {
    constexpr uint32_t rate = 2048000, packet = 16384;
    const VfoSettings initial{VfoMode::Nfm, kOffset, 12500, false, -120};
    wp3_legacy::ReceiverDsp legacy(rate);
    VfoConsumer vfo(kCenter + kOffset, 1, initial);
    std::vector<float> oldPcm;
    std::array<cf32, packet> normalized;
    BlockMeta meta{};
    meta.sampleRate = rate;
    meta.centerHz = kCenter;
    meta.generation = 1;
    meta.count = packet;
    vfo.reconfigure(meta);
    const auto feed = [&](const std::vector<uint8_t>& bytes, uint64_t revision, uint64_t pcmFirst) {
        const auto converted = convertCu8(bytes.data(), bytes.size(), meta.count, normalized.data(), normalized.size());
        CHECK(converted.valid);
        legacy.process(bytes.data(), bytes.size(), oldPcm);
        vfo.process(normalized.data(), meta);
        VfoPcmBlock block;
        CHECK(vfo.read(1, revision, block) && block.count == oldPcm.size());
        CHECK(block.firstPcm == pcmFirst && block.sourceThrough == meta.first + meta.count);
        CHECK(std::memcmp(oldPcm.data(), block.raw.data(), oldPcm.size() * sizeof(float)) == 0);
        meta.first += meta.count;
        return block;
    };

    for (const auto mode : {VfoMode::Nfm, VfoMode::Usb, VfoMode::Lsb, VfoMode::Usb, VfoMode::Nfm}) {
        const auto width = mode == VfoMode::Nfm ? 12500u : 2800u;
        const auto settings = VfoSettings{mode, kOffset + 333, width, true, -120};
        const auto legacyMode = mode == VfoMode::Nfm ? 1 : (mode == VfoMode::Usb ? 3 : 4);
        CHECK(legacy.configure(legacyMode, width, -120, true));
        legacy.tune(settings.offsetHz);
        const auto revision = vfo.configure(1, settings);
        CHECK(revision);
        const auto input = fixture(rate, settings, packet, false, false);
        const auto anchor = meta.first;
        const auto block = feed(input, revision, 0);
        CHECK(block.sourceAnchor == anchor);
        for (uint64_t i = 1; i < 8; ++i) feed(input, revision, i * block.count);
        CHECK(std::any_of(oldPcm.begin(), oldPcm.end(), [](float x) { return std::abs(x) > .001f; }));

        const auto missing = meta.first;
        meta.first += 137;
        vfo.gap({1, 1, SampleRange{missing, meta.first}, 0, 0, 0, false});
        legacy.discontinuity();
        legacy.tune(settings.offsetHz);
        const auto afterGap = feed(input, revision, 0);
        CHECK(afterGap.boundary.epoch != block.boundary.epoch && afterGap.sourceAnchor == missing + 137);
        CHECK(afterGap.boundary.gap && afterGap.boundary.gap->missing &&
              afterGap.boundary.gap->missing->first == missing && afterGap.boundary.gap->missing->end == missing + 137);
        for (uint64_t i = 1; i < 8; ++i) feed(input, revision, i * afterGap.count);
        CHECK(std::any_of(oldPcm.begin(), oldPcm.end(), [](float x) { return std::abs(x) > .001f; }));
    }
    std::puts("PASS legacy mode return and known-gap raw parity (five transitions at 2.048 MS/s)");
}

class Slow final : public IqConsumer {
public:
    ConsumerSpec spec() const override { return {}; }
    void process(const cf32*, const BlockMeta&) override {
        entered.store(true);
        waitFor([&] { return release.load(); });
    }
    std::atomic<bool> entered{false}, release{false};
};

void lifecycle() {
    constexpr uint32_t rate = 2000000;
    const auto config = IqPool::Config::forDepth(rate, kPacket, 150ms);
    IqPool pool(config);
    const VfoSettings nfm{VfoMode::Nfm, kOffset, 12500, false, -120};
    const auto vfo = std::make_shared<VfoConsumer>(kCenter + kOffset, 1, nfm, config.slots);
    const auto spectrum = std::make_shared<SpectrumConsumer>();
    const auto slow = std::make_shared<Slow>();
    const auto a = pool.attach(vfo), b = pool.attach(spectrum), c = pool.attach(slow);
    for (const auto& attachment : {a, b, c}) CHECK(attachment.status == IqPool::AttachStatus::Attached);
    const auto iq = fixture(rate, nfm, kPacket, true, false);
    uint64_t blocks = 0, first = 0;
    uint32_t generation = 1;
    auto currentRate = rate;
    auto center = kCenter;
    const auto offer = [&](bool unknown = false) {
        CHECK(pool.pushCs16(iq.data(), iq.size(), kPacket, {first, currentRate, center, generation, unknown})
              == IqPool::Push::Published);
        ++blocks;
        first += kPacket;
    };
    const auto drain = [&] {
        waitFor([&] {
            const auto x = pool.consumerStats(a.handle), y = pool.consumerStats(b.handle);
            return x && y && x->blocks == blocks && y->blocks == blocks;
        });
    };
#ifdef WP3_ALLOCATIONS
    startAllocationProbe();
#endif
    offer();
    drain();
    waitFor([&] { return slow->entered.load(); });
    std::this_thread::sleep_for(100ms);
    for (int i = 0; i < 50; ++i) offer();
    drain();
    VfoPcmBlock pcm;
    uint64_t next = 0;
    while (vfo->read(1, 1, pcm)) {
        CHECK(pcm.firstPcm == next && !pcm.boundary.gap && pcm.raw[0] == pcm.playback[0]);
        next += pcm.count;
    }
    CHECK(next == first * kVfoPcmRate / rate);
    const auto initialEpoch = vfo->epoch();
    for (int i = 0; i < 88; ++i) {
        offer();
        drain();
        CHECK(vfo->read(1, 1, pcm) && pcm.firstPcm == next);
        next += pcm.count;
    }
    slow->release.store(true);
    waitFor([&] {
        const auto state = pool.consumerStats(c.handle);
        return state && state->blocks + state->skippedBlocks == blocks && state->skippedBlocks > 0;
    });

    const auto offsetRevision = vfo->configure(1, {VfoMode::Nfm, kOffset + 20000, 12500, false, -120});
    offer();
    drain();
    CHECK(vfo->read(1, offsetRevision, pcm) && pcm.firstPcm == next && pcm.boundary.epoch == initialEpoch);
    CHECK(vfo->configure(1, {VfoMode::Usb, kOffset, 12500, true, -120}) == 0);
    offer(); // queued output from the old revision
    drain();
    for (auto mode : {VfoMode::Usb, VfoMode::Lsb, VfoMode::Nfm}) {
        const auto prior = vfo->epoch();
        const auto anchor = first;
        const auto revision = vfo->configure(1, {mode, kOffset,
            mode == VfoMode::Nfm ? 12500u : 2800u, true, -120});
        CHECK(revision > offsetRevision);
        offer();
        drain();
        CHECK(vfo->read(1, revision, pcm) && pcm.revision == revision);
        CHECK(pcm.boundary.epoch != prior && pcm.firstPcm == 0 && pcm.sourceAnchor == anchor);
    }

    const auto missing = first;
    first += 137;
    offer();
    drain();
    CHECK(vfo->read(1, 1, pcm) && pcm.firstPcm == 0 && pcm.sourceAnchor == missing + 137);
    CHECK(pcm.boundary.gap && pcm.boundary.gap->missing && !pcm.boundary.gap->unlocated);
    CHECK(pcm.boundary.gap->missing->first == missing && pcm.boundary.gap->missing->end == missing + 137);
    offer(true);
    drain();
    CHECK(vfo->read(1, 1, pcm) && pcm.boundary.gap && pcm.boundary.gap->unlocated);

    ++generation;
    currentRate = 1024000;
    center += 1000;
    first = 9000;
    const auto rev = vfo->configure(2, nfm);
    CHECK(rev && vfo->configure(1, nfm) == 0);
    offer();
    drain();
    CHECK(!vfo->read(1, 1, pcm) && vfo->read(2, rev, pcm));
    CHECK(pcm.centerHz == center && pcm.sourceAnchor == 9000 && pcm.firstPcm == 0 && pcm.sourceRate == currentRate);
#ifndef WP3_ALLOCATIONS
    std::thread control([&] {
        for (int i = 0; i < 100; ++i) {
            const auto settings = i % 2 ? nfm : VfoSettings{VfoMode::Usb, kOffset, 2800, true, -120};
            CHECK(vfo->configure(2, settings) > rev);
            std::this_thread::sleep_for(100us);
        }
    });
    uint64_t lastRevision = rev;
    for (int i = 0; i < 100; ++i) {
        offer();
        drain();
        CHECK(vfo->read(2, rev, pcm) && pcm.revision >= lastRevision);
        lastRevision = pcm.revision;
    }
    control.join();
    std::puts("PASS overlapping control/worker mode updates");
#endif
    CHECK(vfo->stats().poolSkippedBlocks == 0 && spectrum->stats().poolSkippedBlocks == 0);
    CHECK(vfo->stats().outputDroppedPcm == 0 && pool.producerStats()->droppedIncomingBlocks == 0);
#ifdef WP3_ALLOCATIONS
    CHECK(stopAllocationProbe() == 0);
    std::puts("PASS zero callback allocations (positive malloc control)");
#endif
    const auto lag = pool.consumerStats(c.handle)->skippedBlocks;
    CHECK(pool.stop(2s) == IqPool::Completion::Complete);
    std::printf("PASS lifecycle catchup=50 pause_ms=100 independent_slow_skips=%llu "
                "vfo_skips=0 spectrum_skips=0 pcm_drops=0 exact_gap_complex=137 mode_and_generation_epochs=1\n",
                (unsigned long long)lag);
}

}  // namespace

int main() {
    std::setvbuf(stdout, nullptr, _IOLBF, 0);
#ifndef WP3_ALLOCATIONS
    parity();
    nativeRates();
    transitionParity();
#endif
    lifecycle();
}
