// SPDX-License-Identifier: GPL-3.0-or-later
#include "dmr_iq.h"
#include "consumers/dmr_pool_consumer.h"
#include "pool/iq_pool.h"
#include "pool/iq_convert.h"

#include <algorithm>
#include <cassert>
#include <chrono>
#include <cmath>
#include <cstdio>
#include <stdexcept>
#include <thread>
#include <tuple>

using namespace sdr;
using namespace zare;
using namespace std::chrono_literals;

namespace {
constexpr uint64_t Origin = (1ULL << 42) + 17;
constexpr int64_t Center = 433000000;
constexpr double Pi = 3.14159265358979323846;

template<class Predicate>
void waitFor(Predicate ready) {
    const auto deadline = std::chrono::steady_clock::now() + 3s;
    while (!ready()) {
        if (std::chrono::steady_clock::now() >= deadline)
            throw std::runtime_error("DMR pool test timed out");
        std::this_thread::yield();
    }
}

auto fields(const DmrAudio& a) {
    return std::tie(a.encoded,a.parameters,a.pcm,a.inputSample,a.pcmIndex,a.call,a.revision,
                    a.source,a.target,a.slot,a.color,a.corrections,a.inputKind,a.slotKnown,
                    a.inputGeneration,a.concealed,a.group,a.privacyOverride,a.privacy,
                    a.decrypted,a.keyId,a.algorithm,a.activityId);
}

auto fields(const DmrCallEvent& a) {
    return std::tie(a.kind,a.reason,a.id,a.sample,a.slot,a.privacy,a.inputKind,a.keyId,
                    a.algorithm,a.source,a.target,a.color,a.group,a.slotKnown,a.decrypted);
}

auto fields(const DmrDataEvent& a) {
    return std::tie(a.kind,a.protection,a.format,a.reason,a.firstSample,a.lastSample,
                    a.source,a.destination,a.slot,a.color,a.inputKind,a.dpf,a.sap,a.slotKnown,
                    a.group,a.addressesKnown,a.duplicate,a.validation,a.ipId,a.messageSequence,
                    a.transmittedUtcMillis,a.text,a.payload);
}

struct Digest {
    uint64_t value = 14695981039346656037ULL;

    void append(uint64_t word) {
        for (int i = 0; i < 8; ++i) {
            value ^= word & 0xff;
            value *= 1099511628211ULL;
            word >>= 8;
        }
    }

    template<class Range>
    void appendBytes(const Range& bytes) {
        append(bytes.size());
        for (uint8_t byte : bytes) append(byte);
    }
};

struct Counts {
    size_t frames = 0, calls = 0, data = 0, pcm = 0, keyed = 0;
    Digest dataDigest, clockDigest;
};

void collect(DmrIqEngine& engine, DmrIqEngine* reference, Counts& counts, FILE* speech) {
    const auto audio = engine.drain(1);
    const auto calls = engine.drainEvents(1);
    const auto data = engine.drainData(1);
    if (reference) {
        const auto a = reference->drain(1);
        const auto c = reference->drainEvents(1);
        const auto d = reference->drainData(1);
        assert(audio.size() == a.size() && calls.size() == c.size() && data.size() == d.size());
        for (size_t i = 0; i < a.size(); ++i)
            assert(fields(audio[i].voice) == fields(a[i].voice) &&
                   audio[i].observedPosition == a[i].observedPosition &&
                   audio[i].generation == a[i].generation && audio[i].ticket == a[i].ticket);
        for (size_t i = 0; i < c.size(); ++i)
            assert(fields(calls[i].event) == fields(c[i].event) &&
                   calls[i].position == c[i].position && calls[i].ticket == c[i].ticket);
        for (size_t i = 0; i < d.size(); ++i)
            assert(fields(data[i].event) == fields(d[i].event) &&
                   data[i].firstPosition == d[i].firstPosition &&
                   data[i].lastPosition == d[i].lastPosition &&
                   data[i].ticket == d[i].ticket && data[i].generation == d[i].generation &&
                   data[i].inputGeneration == d[i].inputGeneration);
    }
    counts.frames += audio.size();
    counts.calls += calls.size();
    counts.data += data.size();
    for (const auto& row : data) {
        const auto& e = row.event;
        assert(row.firstPosition.sample >= Origin && row.lastPosition.sample >= row.firstPosition.sample);
        assert(row.firstPosition.third < 3 && row.lastPosition.third < 3);
        auto& digest = counts.dataDigest;
        digest.append(uint64_t(e.kind));
        digest.append(uint64_t(e.protection));
        digest.append(uint64_t(e.format));
        digest.append(uint64_t(e.reason));
        digest.append(e.source);
        digest.append(e.destination);
        digest.append(e.slot);
        digest.append(e.color);
        digest.append(uint64_t(e.inputKind));
        digest.append(e.dpf);
        digest.append(e.sap);
        digest.append(e.slotKnown);
        digest.append(e.group);
        digest.append(e.addressesKnown);
        digest.append(e.duplicate);
        digest.append(e.validation);
        digest.append(e.ipId);
        digest.append(e.messageSequence);
        digest.append(e.transmittedUtcMillis.has_value());
        digest.append(e.transmittedUtcMillis.value_or(0));
        digest.appendBytes(e.text);
        digest.appendBytes(e.payload);
        counts.clockDigest.append(row.firstPosition.sample);
        counts.clockDigest.append(row.firstPosition.third);
        counts.clockDigest.append(row.lastPosition.sample);
        counts.clockDigest.append(row.lastPosition.third);
    }
    for (const auto& frame : audio) {
        assert(frame.observedPosition.sample >= Origin && frame.observedPosition.third < 3);
        counts.keyed += frame.voice.decrypted;
        counts.clockDigest.append(frame.observedPosition.sample);
        counts.clockDigest.append(frame.observedPosition.third);
        assert(std::fwrite(frame.voice.pcm.data(), sizeof(int16_t), 160, speech) == 160);
    }
}

void fixture(const char* input, int rate, int offset, size_t chunk, bool cs16,
             int algorithm, const char* output) {
    const DmrIqSource source{"host-fixture", "epoch-one", rate, Center, Center+offset, {}};
    IqPool pool({16, uint32_t(chunk), 2, 8});
    auto consumer = std::make_shared<DmrPoolConsumer>(source, 8);
    const auto attachment = pool.attach(consumer);
    assert(attachment.status == IqPool::AttachStatus::Attached);
    DmrIqFrontend frontend(source);
    frontend.reset(Origin);
    DmrIqEngine pooled, legacy;
    pooled.startPcm(source, Origin, 1);
    pooled.enableCallEvents();
    if (cs16) legacy.startPcm(source, Origin, 1);
    else legacy.start(source, Origin, 1);
    legacy.enableCallEvents();
    if (algorithm) {
        std::array<uint8_t,32> key{};
        for (size_t i = 0; i < key.size(); ++i) key[i] = uint8_t(i);
        pooled.setKey(key.data(), dmrKeyBytes(algorithm), algorithm, 7);
        legacy.setKey(key.data(), dmrKeyBytes(algorithm), algorithm, 7);
    }
    std::vector<uint8_t> bytes(chunk * (cs16 ? 4 : 2));
    std::array<cf32,DmrIqFrontend::MaxComplex> normalized{};
    FILE* file = std::fopen(input, "rb");
    FILE* speech = std::fopen(output, "wb");
    assert(file && speech);
    Counts counts;
    uint64_t first = Origin;
    while (const auto byteCount = std::fread(bytes.data(), 1, bytes.size(), file)) {
        const uint32_t count = byteCount / (cs16 ? 4 : 2);
        assert(count && byteCount == count * (cs16 ? 4 : 2));
        const InputMeta meta{first, uint32_t(rate), Center, 17};
        const auto pushed = cs16 ? pool.pushCs16(bytes.data(), byteCount, count, meta)
                                 : pool.pushCu8(bytes.data(), byteCount, count, meta);
        assert(pushed == IqPool::Push::Published);
        DmrPoolBatch batch;
        waitFor([&] { return consumer->read(batch); });
        assert(consumer->current(batch.epoch) && batch.origin == Origin &&
               batch.input.first == first && batch.input.count == count);
        if (cs16) {
            assert(convertCs16(bytes.data(),byteCount,count,normalized.data(),normalized.size()).valid);
            const auto block = frontend.processCf32(normalized.data(),count,first);
            assert(block.first == batch.audio.first && block.count == batch.audio.count &&
                   block.pcm == batch.audio.pcm);
            assert(legacy.pushPcm(block,first,first+count,1));
        } else {
            const auto block = frontend.process(bytes.data(), byteCount, first);
            assert(block.first == batch.audio.first && block.count == batch.audio.count &&
                   block.pcm == batch.audio.pcm);
            assert(legacy.push(bytes.data(), byteCount, first, 1));
        }
        assert(pooled.pushPcm(batch.audio, first, first + count, 1));
        counts.pcm += batch.audio.count;
        collect(pooled, &legacy, counts, speech);
        first += count;
    }
    waitFor([&] {
        auto progress = consumer->progress();
        return progress && progress->generation == 17 && progress->through == first;
    });
    assert(pool.detach(attachment.handle, 1s) == IqPool::Completion::Complete);
    DmrPoolBatch empty;
    assert(!consumer->read(empty));
    pooled.finish(1);
    legacy.finish(1);
    collect(pooled, &legacy, counts, speech);
    assert(!pooled.pushPcm(empty.audio, first, first + 1, 1));
    assert(consumer->stats().overflowBlocks == 0 && consumer->stats().staleBlocks == 0);
    consumer->retire();
    assert(!consumer->current(consumer->epoch()));
    if (algorithm) assert(counts.keyed > 0 && counts.keyed == counts.frames);
    std::fclose(file);
    std::fclose(speech);
    std::printf("rate=%d offset=%d chunk=%zu cs16=%d samples=%llu discriminator=%zu speech=%zu calls=%zu data=%zu keyed=%zu dataDigest=%llu clockDigest=%llu\n",
                rate, offset, chunk, cs16, (unsigned long long)(first-Origin), counts.pcm,
                counts.frames, counts.calls, counts.data, counts.keyed,
                (unsigned long long)counts.dataDigest.value, (unsigned long long)counts.clockDigest.value);
}

void clocks(int rate) {
    DmrIqFrontend frontend({"clock", "tone", rate, Center, Center+100000, {}});
    frontend.reset(Origin);
    double squared = 0, maxClockError = 0;
    size_t measured = 0;
    const double lag = (rate == 2000000 ? 188 : 480) + 1 + 446.0 * rate / 256000.0;
    std::array<cf32, 4096> input;
    for (size_t first = 0; first < size_t(rate/8); first += input.size()) {
        for (size_t i = 0; i < input.size(); ++i) {
            const double t = (first+i)/double(rate);
            const double phase = 2*Pi*100000*t + 5*std::sin(2*Pi*300*t);
            input[i] = {std::lround(25600*std::cos(phase))/32768.0f,
                        std::lround(25600*std::sin(phase))/32768.0f};
        }
        auto block = frontend.processCf32(input.data(), input.size(), Origin+first);
        for (size_t i = 0; i < block.count; ++i) {
            const auto ordinal = block.first+i;
            const auto p = frontend.position(ordinal);
            const double source = (p.sample-Origin) + p.third/3.0;
            maxClockError = std::max(maxClockError, std::abs(source-(ordinal*rate/48000.0-lag)));
            if (ordinal < 400) continue;
            const double expected = 12288*std::cos(2*Pi*300*source/rate);
            squared += std::pow(block.pcm[i]-expected,2);
            ++measured;
        }
    }
    const double rms = std::sqrt(squared/measured);
    assert(measured > 5000 && rms < 30 && maxClockError <= 1.0/24+1e-8);
    std::printf("rate=%d toneRmsS16=%.4f maxMappingErrorComplex=%.9f measuredPcm=%zu\n",
                rate, rms, maxClockError, measured);
}

class Peer final : public IqConsumer {
public:
    ConsumerSpec spec() const override { return {}; }
    void process(const cf32*, const BlockMeta&) override { ++seen; }
    std::atomic<uint64_t> seen{0};
};

void lifecycle(bool cs16) {
    IqPool pool({16, 4096, 2, 8});
    const DmrIqSource source{"test","segment",1024000,Center,Center,{}};
    auto consumer = std::make_shared<DmrPoolConsumer>(source, 1);
    auto peer = std::make_shared<Peer>();
    auto dmr = pool.attach(consumer);
    auto other = pool.attach(peer);
    assert(dmr.status == IqPool::AttachStatus::Attached && other.status == dmr.status);
    std::array<uint8_t,16384> iq{};
    uint64_t delivered = 0;
    auto push = [&](uint64_t first, uint32_t gen, bool gap=false, int64_t center=Center) {
        auto result = cs16
            ? pool.pushCs16(iq.data(),iq.size(),4096,{first,1024000,center,gen,gap})
            : pool.pushCu8(iq.data(),iq.size()/2,4096,{first,1024000,center,gen,gap});
        assert(result == IqPool::Push::Published);
        ++delivered;
        waitFor([&] {
            auto p = consumer->progress();
            return p && p->generation == gen && p->through == first+4096 && peer->seen == delivered;
        });
    };
    DmrPoolBatch b;
    push(0, 1);
    auto old = consumer->epoch();
    push(4096, 1); // DMR reader deliberately stalled. Peer sees both blocks.
    assert(!consumer->current(old) && !consumer->read(b));
    const auto dropped = consumer->stats();
    assert(dropped.overflowBlocks == 1 && dropped.staleBlocks == 1 &&
           dropped.overflowComplex == 4096 && dropped.staleComplex == 4096);
    push(12288, 1); // known 4096-complex source gap after overflow
    assert(consumer->read(b) && b.origin == 12288);
    assert(consumer->stats().knownMissingComplex == 4096);
    DmrIqEngine engine;
    engine.startPcm(source, b.origin, 1);
    assert(engine.pushPcm(b.audio, b.input.first, b.input.first + b.input.count, 1));
    DmrIqDataEvent queued;
    queued.ticket = 1;
    queued.generation = engine.generation();
    queued.inputGeneration = engine.voiceInputRevision();
    assert(engine.current(queued));
    engine.setKey(nullptr, 0, -1, -1);
    assert(!engine.current(queued));
    queued.generation = engine.generation();
    queued.inputGeneration = engine.voiceInputRevision();
    assert(engine.current(queued));
    old = b.epoch;
    push(16384, 1, true); // unlocated gap without clock jump
    assert(!consumer->current(old) && consumer->read(b) && b.origin == 16384);
    assert(consumer->stats().unlocatedGaps == 1);
    engine.startPcm(source, b.origin, 2);
    assert(!engine.current(queued));
    assert(!engine.pushPcm(b.audio, b.input.first, b.input.first + b.input.count, 1));
    assert(engine.drain(1).empty() && engine.drainData(1).empty() && engine.drainEvents(1).empty());
    old = b.epoch;
    push(0, 2, false, Center+100000); // plan mismatch after retune
    assert(!consumer->current(old) && !consumer->read(b));
    assert(consumer->stats().rejectedComplex == 4096);
    push(0, 3); // restart same source clock on new generation
    assert(consumer->read(b) && b.origin == 0 && b.input.generation == 3);
    consumer->retire(); // explicit Stop before detach
    assert(!consumer->current(b.epoch) && !consumer->read(b));
    assert(pool.detach(dmr.handle, 1s) == IqPool::Completion::Complete);
    assert(pool.stop(1s) == IqPool::Completion::Complete);
    const auto totals = pool.producerStats();
    assert(totals && totals->publishedBlocks == delivered && !totals->droppedIncomingBlocks);
    std::puts("lifecycle: exact overflow/stale/known/unlocated loss, independent peer, retune, key/source tickets, restart, stop and detach PASS");
}
}

int main(int argc, char** argv) {
    if (argc == 1) {
        lifecycle(false);
        lifecycle(true);
        clocks(2000000);
        clocks(5120000);
    } else {
        assert(argc == 8);
        fixture(argv[1], std::stoi(argv[2]), std::stoi(argv[3]), std::stoul(argv[4]),
                std::stoi(argv[5]) != 0, std::stoi(argv[6]), argv[7]);
    }
}
