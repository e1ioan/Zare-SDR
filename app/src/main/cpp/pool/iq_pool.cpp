#include "iq_pool.h"

#include "iq_convert.h"

#include <algorithm>
#include <array>
#include <atomic>
#include <cerrno>
#include <climits>
#include <cmath>
#include <future>
#include <limits>
#include <mutex>
#include <linux/futex.h>
#include <stdexcept>
#include <sys/syscall.h>
#include <thread>
#include <time.h>
#include <unistd.h>

namespace sdr {
namespace {

using Clock = std::chrono::steady_clock;
using namespace std::chrono_literals;

constexpr uint32_t kMaxConsumers = 6;
constexpr uint32_t kMaxSlots = IqPool::Config::kMaxSlots;
constexpr uint64_t kMax = std::numeric_limits<uint64_t>::max();

constexpr uint64_t kClosed = 0x80;
constexpr uint64_t kLeases = 0x7f;
constexpr unsigned kSequenceShift = 8;
constexpr uint64_t kMaxSequence = kMax >> kSequenceShift;

static_assert(std::atomic<uint64_t>::is_always_lock_free &&
              std::atomic<bool>::is_always_lock_free,
              "The pool requires lock-free state and diagnostics atomics");
static_assert(__atomic_always_lock_free(sizeof(uint32_t), nullptr),
              "The pool requires a lock-free futex word");

uint64_t sequence(uint64_t state) noexcept {
    return state >> kSequenceShift;
}

uint64_t ns(Clock::duration duration) noexcept {
    return std::chrono::duration_cast<std::chrono::nanoseconds>(duration).count();
}

uint64_t add(uint64_t left, uint64_t right = 1) noexcept {
    return left + std::min(right, kMax - left);
}

// One writer at a time. Payload is also atomic, so an unsuccessful read is
// race-free. Sequential consistency makes equal even versions a coherent read.
template <size_t N>
class Snapshot {
public:
    using Values = std::array<uint64_t, N>;

    Snapshot() noexcept {
        for (auto& field : fields_) {
            field.store(0, std::memory_order_relaxed);
        }
    }

    void write(const Values& values) noexcept {
        const uint64_t version = version_.load(std::memory_order_relaxed);
        if (version == kMax - 1) {
            return; // never reuse a version, even at the diagnostic lifetime limit
        }
        version_.store(version + 1);
        for (size_t i = 0; i < N; ++i) {
            fields_[i].store(values[i]);
        }
        version_.store(version + 2);
    }

    std::optional<Values> read() const noexcept {
        for (unsigned attempt = 0; attempt < 4; ++attempt) {
            const uint64_t before = version_.load();
            if (before & 1) {
                continue;
            }
            Values values{};
            for (size_t i = 0; i < N; ++i) {
                values[i] = fields_[i].load();
            }
            if (before == version_.load()) {
                return values;
            }
        }
        return std::nullopt;
    }

private:
    std::atomic<uint64_t> version_{0};
    std::array<std::atomic<uint64_t>, N> fields_;
};

enum ProducerField {
    Published, PublishedSamples, Dropped, DroppedSamples, Invalid, OutOfOrder,
    Limit, RailHits, KnownRails, ProducerFieldCount
};
enum ConsumerField {
    Blocks, Samples, Skipped, KnownSkippedSamples, SkipsUnknown, Gaps, MissingSamples,
    UnlocatedGaps, MaxLag, MaxLease, LongLeases, Failures, CpuNs, CpuKnown, ConsumerFieldCount
};
enum StopField { Waits, Timeouts, MaxWait, StopFieldCount };

struct Block {
    BlockMeta meta{};
    uint64_t publishedSamplesThrough = 0;
    uint64_t droppedBlocksThrough = 0;
    uint64_t unknownThrough = 0;  // marker on the pool's attempted sample tally
};

struct Slot {
    std::atomic<uint64_t> state{0};
    std::unique_ptr<cf32[]> samples;
    Block block;
};

struct Worker {
    std::atomic<uint64_t> ticket{0};
    std::atomic<uint64_t> overdueAt{0};
    std::atomic<bool> cancel{false};
    std::atomic<bool> exitNotificationFailed{false};
    std::future<void> exited;
#ifdef SDR_IQ_POOL_TESTING
    std::atomic<uint64_t> parks{0}, wakes{0}, mismatches{0};
#endif
    Snapshot<ConsumerFieldCount> snapshot;
    uintptr_t identity = 0;  // control owner only
    std::thread thread;
};

struct Lease {
    Slot* slot;
    ~Lease() {
        if (slot) {
            slot->state.fetch_sub(1, std::memory_order_acq_rel);
        }
    }
    Lease(const Lease&) = delete;
    Lease& operator=(const Lease&) = delete;
    explicit Lease(Slot* acquired) noexcept : slot(acquired) {}
};

IqPool::Config checked(IqPool::Config config) {
    if (config.maxConsumers == 0 || config.maxConsumers > kMaxConsumers ||
        config.slots > kMaxSlots || config.retainedBlocks == 0 ||
        uint64_t(config.retainedBlocks) + config.maxConsumers + 1 > config.slots ||
        config.maxComplex == 0 || config.maxComplex > kMaxIqComplex) {
        throw std::invalid_argument("Invalid IQ pool bounds");
    }
    return config;
}

bool validSpec(const ConsumerSpec& spec) noexcept {
    switch (spec.kind) {
        case ConsumerSpec::Kind::FullSpan:
            return spec.channelHz == 0 && spec.bandwidthHz == 0 &&
                   spec.outputRate == 0 && spec.minRate == 0;
        case ConsumerSpec::Kind::Channel:
            return spec.channelHz > 0 && std::isfinite(spec.bandwidthHz) &&
                   spec.bandwidthHz > 0 && spec.outputRate > 0 && spec.minRate == 0;
        case ConsumerSpec::Kind::Wide:
            return spec.channelHz == 0 && spec.bandwidthHz == 0 &&
                   spec.outputRate == 0 && spec.minRate > 0;
    }
    return false;
}

bool validTimeout(std::chrono::milliseconds timeout) noexcept {
    return timeout >= 0ms && timeout <= 24h;
}

void sampleCpu(Snapshot<ConsumerFieldCount>::Values& stats) noexcept {
#if defined(CLOCK_THREAD_CPUTIME_ID)
    timespec time{};
    if (clock_gettime(CLOCK_THREAD_CPUTIME_ID, &time) == 0) {
        stats[CpuKnown] = 1;
        stats[CpuNs] = static_cast<uint64_t>(time.tv_sec) * 1000000000 + time.tv_nsec;
        return;
    }
#endif
    stats[CpuKnown] = 0;
    stats[CpuNs] = 0;
}

}  // namespace

struct IqPool::Impl {
    explicit Impl(Config bounds) : config(checked(bounds)), slots(new Slot[config.slots]) {
        for (uint32_t i = 0; i < config.slots; ++i) {
            slots[i].samples = std::make_unique<cf32[]>(config.maxComplex);
        }
    }

    // Only the producer closes slots. A failed fast claim leaves that slot
    // closed until the bounded sweep has found a safe destination.
    Slot* reserveSlot(uint64_t latest) noexcept {
        const uint64_t oldestProtected = latest >= config.retainedBlocks
            ? latest - config.retainedBlocks + 1 : 1;
        Slot* oldest = nullptr;
        uint64_t oldestSequence = kMax;
        for (uint32_t i = 0; i < config.slots; ++i) {
            const auto state = slots[i].state.load(std::memory_order_relaxed);
            const auto seq = sequence(state);
            if ((state & kLeases) == 0 && seq < oldestProtected &&
                seq < oldestSequence) {
                oldest = &slots[i];
                oldestSequence = seq;
            }
        }
        if (oldest && (oldest->state.fetch_or(kClosed, std::memory_order_acq_rel) & kLeases) == 0) {
            return oldest;
        }

        for (uint32_t i = 0; i < config.slots; ++i) {
            auto& state = slots[i].state;
            if (sequence(state.load(std::memory_order_relaxed)) < oldestProtected) {
                state.fetch_or(kClosed, std::memory_order_acq_rel);
            }
        }
        oldest = nullptr;
        oldestSequence = kMax;
        for (uint32_t i = 0; i < config.slots; ++i) {
            const auto state = slots[i].state.load(std::memory_order_acquire);
            if ((state & kClosed) && (state & kLeases) == 0 && sequence(state) < oldestSequence) {
                oldest = &slots[i];
                oldestSequence = sequence(state);
            }
        }
        for (uint32_t i = 0; i < config.slots; ++i) {
            auto& slot = slots[i];
            if (&slot != oldest && (slot.state.load(std::memory_order_relaxed) & kClosed)) {
                slot.state.fetch_and(~kClosed, std::memory_order_acq_rel);
            }
        }
        return oldest;
    }

    Push reject(Push result, ProducerField field) noexcept {
        producerValues[field] = add(producerValues[field]);
        producerSnapshot.write(producerValues);
        return result;
    }

    Push push(const uint8_t* in, size_t byteCount, uint32_t count, const InputMeta& input,
              IqFormat format, RailDefinition rails) noexcept {
        if (!accepting.load(std::memory_order_acquire)) {
            return Push::Stopped;
        }
        const bool cu8 = format == IqFormat::CU8;
        const size_t bytesPerComplex = cu8 ? 2 : (format == IqFormat::CF32_LE ? 8 : 4);
        if (!in || count == 0 || count > config.maxComplex ||
            byteCount != count * bytesPerComplex || input.sampleRate == 0 ||
            input.centerHz < 0 || input.first > kMax - count || (!cu8 && !validCs16Rails(rails))) {
            return reject(Push::Invalid, Invalid);
        }
        if (format == IqFormat::CF32_LE) {
            for (size_t i = 0; i < byteCount; i += 4)
                if (!std::isfinite(floatLe(in + i))) return reject(Push::Invalid, Invalid);
        }
        const bool sameGeneration = lastInput && lastInput->generation == input.generation;
        if (lastInput && (input.generation < lastInput->generation ||
                          (sameGeneration && input.first < inputEnd))) {
            return reject(Push::OutOfOrder, OutOfOrder);
        }
        if (sameGeneration && (input.centerHz != lastInput->centerHz ||
                               input.sampleRate != lastInput->sampleRate ||
                               format != lastFormat || rails.kind != lastRails.kind ||
                               rails.low != lastRails.low || rails.high != lastRails.high)) {
            return reject(Push::Invalid, Invalid);
        }
        const uint64_t latest = newest.load(std::memory_order_relaxed);
        if (latest == kMaxSequence || attemptedSamples > kMax - count) {
            return reject(Push::Limit, Limit);
        }

        const bool changed = lastInput && !sameGeneration;
        const bool sourceGap = sameGeneration && input.first > inputEnd;
        attemptedSamples += count;
        if (input.discontinuity) {
            unknownThrough = attemptedSamples;
        }
        lastInput = input;
        inputEnd = input.first + count;
        lastFormat = format;
        lastRails = rails;

        Slot* slot = reserveSlot(latest);
        if (!slot) {
            ++producerValues[Dropped];
            producerValues[DroppedSamples] += count;
            pendingDrop = true;
            producerSnapshot.write(producerValues);
            // The defensive sweep may have reopened a slot without publishing.
            wakeWorkers();
            return Push::Exhausted;
        }
        const auto converted = cu8
            ? convertCu8(in, byteCount, count, slot->samples.get(), config.maxComplex)
            : format == IqFormat::CF32_LE ? convertCf32(in, byteCount, count, slot->samples.get(), config.maxComplex)
            : convertCs16(in, byteCount, count, slot->samples.get(), config.maxComplex, rails);
        BlockMeta meta{};
        static_cast<InputMeta&>(meta) = input;
        meta.count = count;
        meta.sourceFormat = format;
        meta.rails = rails;
        meta.clipped = converted.clipped;
        meta.discontinuity = input.discontinuity || changed || sourceGap || pendingDrop;
        pendingDrop = false;

        producerValues[Published] = latest + 1;
        producerValues[PublishedSamples] += count;
        producerValues[RailHits] += meta.clipped;
        if (rails.kind != RailKind::Unknown) {
            producerValues[KnownRails] += count;
        }
        slot->block = {meta, producerValues[PublishedSamples], producerValues[Dropped], unknownThrough};
        slot->state.store((latest + 1) << kSequenceShift, std::memory_order_release);
        newest.store(latest + 1, std::memory_order_release);
        producerSnapshot.write(producerValues);
        wakeWorkers();
        return Push::Published;
    }

    enum class Lookup { Missing, Closed, Contended, Acquired };

    Lookup acquire(uint64_t wanted, Slot*& acquired) noexcept {
        for (uint32_t i = 0; i < config.slots; ++i) {
            auto& slot = slots[i];
            auto state = slot.state.load(std::memory_order_relaxed);
            if (sequence(state) != wanted) {
                continue;
            }
            if (state & kClosed) {
                return Lookup::Closed;
            }
            if (slot.state.compare_exchange_strong(
                    state, state + 1, std::memory_order_acq_rel, std::memory_order_relaxed)) {
                acquired = &slot;
                return Lookup::Acquired;
            }
            // A competing worker can change the lease count without a publication.
            return Lookup::Contended;
        }
        return Lookup::Missing;
    }

    void wakeWorkers(uint32_t mask = FUTEX_BITSET_MATCH_ANY) noexcept {
        const uint32_t armed = mask == FUTEX_BITSET_MATCH_ANY
            ? __atomic_exchange_n(&armedWorkers, 0, __ATOMIC_ACQ_REL)
            : __atomic_fetch_and(&armedWorkers, ~mask, __ATOMIC_ACQ_REL) & mask;
        if (armed && syscall(SYS_futex, &armedWorkers, FUTEX_WAKE_BITSET_PRIVATE,
                             INT_MAX, nullptr, nullptr, armed) < 0) {
            std::terminate();
        }
    }

    void park(Worker& worker, uint32_t bit) noexcept {
#ifndef SDR_IQ_POOL_TESTING
        (void)worker;
#endif
        const uint32_t expected = __atomic_load_n(&armedWorkers, __ATOMIC_ACQUIRE);
        if (!(expected & bit)) {
            return;
        }
#ifdef SDR_IQ_POOL_TESTING
        worker.parks.fetch_add(1, std::memory_order_relaxed);
        if (beforeWait) {
            beforeWait(beforeWaitContext);
        }
#endif
        const long result = syscall(SYS_futex, &armedWorkers, FUTEX_WAIT_BITSET_PRIVATE,
                                    expected, nullptr, nullptr, bit);
        const int error = result == 0 ? 0 : errno;
#ifdef SDR_IQ_POOL_TESTING
        if (error == 0 || error == EINTR) {
            worker.wakes.fetch_add(1, std::memory_order_relaxed);
        } else if (error == EAGAIN) {
            worker.mismatches.fetch_add(1, std::memory_order_relaxed);
        }
#endif
        if (error && error != EAGAIN && error != EINTR) {
            std::terminate();
        }
    }

    void run(Worker& worker, IqConsumer& consumer, uint64_t cursor, uint32_t bit) noexcept {
        Snapshot<ConsumerFieldCount>::Values stats{};
        std::optional<Block> previous;
        bool armed = false;
        while (!worker.cancel.load(std::memory_order_acquire)) {
            const uint64_t latest = newest.load(std::memory_order_acquire);
            uint64_t selected = cursor;
            Slot* slot = nullptr;
            auto lookup = Lookup::Missing;
            if (cursor <= latest) {
                lookup = acquire(selected, slot);
                if (lookup == Lookup::Missing && selected < latest) {
                    selected = latest;
                    lookup = acquire(selected, slot);
                }
            }
            if (!slot) {
                if (lookup == Lookup::Contended) {
                    std::this_thread::yield();
                } else if (armed) {
                    park(worker, bit);
                    __atomic_fetch_and(&armedWorkers, ~bit, __ATOMIC_RELAXED);
                    armed = false;
                } else {
                    __atomic_fetch_or(&armedWorkers, bit, __ATOMIC_ACQ_REL);
                    armed = true; // check newest and cancel again before parking
                }
                continue;
            }
            if (armed) {
                __atomic_fetch_and(&armedWorkers, ~bit, __ATOMIC_RELAXED);
                armed = false;
            }

            const auto start = Clock::now();
            const Block current = slot->block;
            const auto& meta = current.meta;
            const uint64_t leaseBudget = (4000000000ULL * meta.count + meta.sampleRate - 1) /
                                         meta.sampleRate;
            worker.overdueAt.store(add(ns(start.time_since_epoch()), leaseBudget),
                                   std::memory_order_release);
            bool failed = false;
            {
                const Lease lease(slot);
                if (!worker.cancel.load(std::memory_order_acquire)) {
                    failed = !deliver(consumer, *slot, current, previous, selected - cursor, stats);
                }
            }
            worker.overdueAt.store(0, std::memory_order_release);

            const uint64_t elapsed = ns(Clock::now() - start);
            stats[MaxLease] = std::max(stats[MaxLease], elapsed);
            stats[LongLeases] = add(stats[LongLeases], elapsed > leaseBudget);
            stats[MaxLag] = std::max(stats[MaxLag], latest - cursor);
            if ((stats[Blocks] & 63) == 1) {
                sampleCpu(stats);
            }
            worker.snapshot.write(stats);
            if (failed) {
                break;
            }
            previous = current;
            cursor = selected + 1;
        }
        if (armed) {
            __atomic_fetch_and(&armedWorkers, ~bit, __ATOMIC_RELAXED);
        }
        sampleCpu(stats);
        worker.snapshot.write(stats);
    }

    bool deliver(IqConsumer& consumer, const Slot& slot, const Block& current,
                        const std::optional<Block>& previous, uint64_t skipped,
                        Snapshot<ConsumerFieldCount>::Values& stats) noexcept {
        const auto& meta = slot.block.meta;
        const bool sameGeneration = previous && previous->meta.generation == meta.generation;
        IqGap gap{previous ? previous->meta.generation : meta.generation, meta.generation,
                  std::nullopt, skipped, std::nullopt, std::nullopt, false};
        if (previous) {
            const auto& prior = previous->meta;
            const uint64_t end = prior.first + prior.count;
            gap.skippedSamples = current.publishedSamplesThrough - meta.count -
                                 previous->publishedSamplesThrough;
            gap.incomingDroppedBlocks = current.droppedBlocksThrough - previous->droppedBlocksThrough;
            if (sameGeneration && meta.first > end) {
                gap.missing = SampleRange{end, meta.first};
            }
            gap.unlocated = current.unknownThrough != previous->unknownThrough ||
                            (!sameGeneration && (skipped || *gap.incomingDroppedBlocks));
        } else {
            gap.unlocated = skipped != 0;
        }

        if (skipped) readerSkips.fetch_add(skipped, std::memory_order_relaxed);
        stats[Skipped] = add(stats[Skipped], skipped);
        if (gap.skippedSamples) {
            stats[KnownSkippedSamples] = add(stats[KnownSkippedSamples], *gap.skippedSamples);
        } else {
            stats[SkipsUnknown] = add(stats[SkipsUnknown], skipped);
        }
        try {
            if (gap.missing || gap.unlocated) {
                stats[Gaps] = add(stats[Gaps]);
                stats[UnlocatedGaps] = add(stats[UnlocatedGaps], gap.unlocated);
                if (gap.missing) {
                    stats[MissingSamples] = add(stats[MissingSamples],
                                                gap.missing->end - gap.missing->first);
                }
                consumer.gap(gap);
            }
            if (!sameGeneration) {
                consumer.reconfigure(meta);
            }
            consumer.process(slot.samples.get(), meta);
            stats[Blocks] = add(stats[Blocks]);
            stats[Samples] = add(stats[Samples], meta.count);
            return true;
        } catch (...) {
            stats[Failures] = add(stats[Failures]);
            return false;
        }
    }

    static void join(Worker& worker) {
        worker.thread.join();
        worker.exited = {};
        worker.identity = 0;
    }

    Completion wait(Worker* target, Clock::time_point deadline) {
        const auto start = Clock::now();
        bool waited = false;
        auto result = Completion::Complete;
        for (uint32_t i = 0; i < config.maxConsumers; ++i) {
            auto& worker = workers[i];
            if ((target && target != &worker) || !worker.thread.joinable()) {
                continue;
            }
            auto status = worker.exited.wait_for(0ms);
            if (status != std::future_status::ready) {
                waited = true;
                status = worker.exited.wait_until(deadline);
            }
            if (worker.exitNotificationFailed.load(std::memory_order_acquire)) {
                result = Completion::ExitNotificationFailed;
                waited = true;
            } else if (status == std::future_status::ready) {
                join(worker);
            } else if (result == Completion::Complete) {
                result = Completion::TimedOut;
            }
        }
        if (waited) {
            stopValues[Waits] = add(stopValues[Waits]);
            stopValues[Timeouts] = add(stopValues[Timeouts], result == Completion::TimedOut);
            stopValues[MaxWait] = std::max(stopValues[MaxWait], ns(Clock::now() - start));
            stopSnapshot.write(stopValues);
        }
        return result;
    }

    const Config config;
    std::unique_ptr<Slot[]> slots;
    std::array<Worker, kMaxConsumers> workers;
    std::atomic<bool> accepting{true};
    std::atomic<uint64_t> newest{0};
    std::atomic<uint64_t> readerSkips{0};
    // The kernel futex ABI compares this aligned 32-bit word directly.
    alignas(4) uint32_t armedWorkers = 0;
#ifdef SDR_IQ_POOL_TESTING
    void (*beforeWait)(void*) = nullptr;
    void* beforeWaitContext = nullptr;
#endif

    Snapshot<ProducerFieldCount> producerSnapshot;
    Snapshot<ProducerFieldCount>::Values producerValues{};
    std::optional<InputMeta> lastInput;
    uint64_t inputEnd = 0;
    uint64_t attemptedSamples = 0;
    uint64_t unknownThrough = 0;
    IqFormat lastFormat{};
    RailDefinition lastRails{};
    bool pendingDrop = false;

    Snapshot<StopFieldCount> stopSnapshot;
    Snapshot<StopFieldCount>::Values stopValues{};
    // Only control calls acquire this lock. The producer, consumers and snapshots never do.
    std::timed_mutex control;
    uint64_t lastTicket = 0;
};

IqPool::Config IqPool::Config::forDepth(uint32_t sampleRate, uint32_t blockComplex,
                                      std::chrono::milliseconds depth, uint32_t maxConsumers) {
    if (!sampleRate || !blockComplex || blockComplex > kMaxIqComplex ||
        !maxConsumers || maxConsumers > kMaxConsumers || depth.count() <= 0) {
        throw std::invalid_argument("Invalid IQ pool time depth");
    }
    const uint64_t blockMilliseconds = uint64_t(blockComplex) * 1000;
    const uint32_t reserve = maxConsumers + 1;
    const uint64_t maxDepth = (kMaxSlots - reserve) * blockMilliseconds / sampleRate;
    if (uint64_t(depth.count()) > maxDepth) {
        throw std::invalid_argument("IQ pool time depth exceeds slot limit");
    }
    const auto retained = uint32_t((uint64_t(depth.count()) * sampleRate + blockMilliseconds - 1)
                                   / blockMilliseconds);
    return {retained + reserve, blockComplex, maxConsumers, retained};
}

IqPool::IqPool() : IqPool(Config{}) {}
IqPool::IqPool(Config config) : impl_(std::make_unique<Impl>(config)) {}

IqPool::~IqPool() {
    impl_->accepting.store(false, std::memory_order_release);
    for (auto& worker : impl_->workers) {
        worker.cancel.store(true, std::memory_order_release);
    }
    impl_->wakeWorkers();
    for (auto& worker : impl_->workers) {
        if (worker.thread.joinable()) {
            Impl::join(worker);
        }
    }
}

IqPool::Push IqPool::pushCu8(const uint8_t* in, size_t byteCount, uint32_t count,
                            const InputMeta& meta) noexcept {
    return impl_->push(in, byteCount, count, meta, IqFormat::CU8, {RailKind::CodeEndpoints});
}

IqPool::Push IqPool::pushCf32(const uint8_t* in, size_t bytes, uint32_t count, const InputMeta& meta) noexcept {
    return impl_->push(in, bytes, count, meta, IqFormat::CF32_LE, {});
}

IqPool::Push IqPool::pushCs16(const uint8_t* in, size_t byteCount, uint32_t count,
                             const InputMeta& meta, RailDefinition rails) noexcept {
    return impl_->push(in, byteCount, count, meta, IqFormat::CS16_LE, rails);
}

IqPool::Attachment IqPool::attach(std::shared_ptr<IqConsumer> consumer, int priority) {
    std::lock_guard<std::timed_mutex> control(impl_->control);
    if (!impl_->accepting.load(std::memory_order_acquire)) {
        return {AttachStatus::Stopped};
    }
    if (priority != 0) {
        return {AttachStatus::UnsupportedPriority};
    }
    if (!consumer) {
        return {AttachStatus::InvalidConsumer};
    }
    const auto identity = reinterpret_cast<uintptr_t>(consumer.get());
    uint32_t index = impl_->config.maxConsumers;
    for (uint32_t i = 0; i < impl_->config.maxConsumers; ++i) {
        const auto& worker = impl_->workers[i];
        if (worker.identity == identity) {
            return {AttachStatus::AlreadyAttached};
        }
        if (!worker.thread.joinable() && index == impl_->config.maxConsumers) {
            index = i;
        }
    }
    if (index == impl_->config.maxConsumers) {
        return {AttachStatus::Full};
    }
    if (impl_->lastTicket == kMax) {
        return {AttachStatus::TicketLimit};
    }
    try {
        if (!validSpec(consumer->spec())) {
            return {AttachStatus::InvalidConsumer};
        }
    } catch (...) {
        return {AttachStatus::InvalidConsumer};
    }

    auto& worker = impl_->workers[index];
    worker.ticket.store(0);
    worker.snapshot.write({});
    worker.overdueAt.store(0, std::memory_order_relaxed);
    worker.cancel.store(false, std::memory_order_relaxed);
    worker.exitNotificationFailed.store(false, std::memory_order_relaxed);
    const uint64_t cursor = std::max<uint64_t>(1, impl_->newest.load(std::memory_order_acquire));
#ifdef SDR_IQ_POOL_TESTING
    worker.parks.store(0, std::memory_order_relaxed);
    worker.wakes.store(0, std::memory_order_relaxed);
    worker.mismatches.store(0, std::memory_order_relaxed);
#endif
    try {
        std::promise<void> exit;
        worker.exited = exit.get_future();
        worker.thread = std::thread([impl = impl_.get(), &worker, cursor, bit = 1U << index,
                                     consumer = std::move(consumer), exit = std::move(exit)]() mutable {
            auto completion = std::move(exit);
            impl->run(worker, *consumer, cursor, bit);
            consumer.reset(); // even a last-reference client destructor is covered by the timeout
            try {
                completion.set_value_at_thread_exit();
            } catch (...) {
                worker.exitNotificationFailed.store(true, std::memory_order_release);
                // Destroying the promise wakes the waiter, which must not join on failure.
            }
        });
    } catch (...) {
        worker.exited = {};
        return {AttachStatus::ThreadStartFailed};
    }
    worker.identity = identity;
    const uint64_t ticket = ++impl_->lastTicket;
    worker.ticket.store(ticket);
    return {AttachStatus::Attached, {index, ticket}};
}

IqPool::Completion IqPool::detach(Handle handle, std::chrono::milliseconds timeout) {
    if (!validTimeout(timeout)) {
        return Completion::InvalidTimeout;
    }
    const auto deadline = Clock::now() + timeout;
    std::unique_lock<std::timed_mutex> control(impl_->control, std::defer_lock);
    if (!control.try_lock_for(deadline - Clock::now())) return Completion::TimedOut;
    if (!handle.ticket || handle.slot >= impl_->config.maxConsumers) {
        return Completion::InvalidHandle;
    }
    auto& worker = impl_->workers[handle.slot];
    if (worker.ticket.load() != handle.ticket) {
        return Completion::InvalidHandle;
    }
    worker.cancel.store(true, std::memory_order_release);
    impl_->wakeWorkers(1U << handle.slot);
    return impl_->wait(&worker, deadline);
}

IqPool::Completion IqPool::stop(std::chrono::milliseconds timeout) {
    if (!validTimeout(timeout)) {
        return Completion::InvalidTimeout;
    }
    const auto deadline = Clock::now() + timeout;
    std::unique_lock<std::timed_mutex> control(impl_->control, std::defer_lock);
    if (!control.try_lock_for(deadline - Clock::now())) return Completion::TimedOut;
    impl_->accepting.store(false, std::memory_order_release);
    for (auto& worker : impl_->workers) {
        worker.cancel.store(true, std::memory_order_release);
    }
    impl_->wakeWorkers();
    return impl_->wait(nullptr, deadline);
}

uint64_t IqPool::skippedReaderBlocks() const noexcept {
    return impl_->readerSkips.load(std::memory_order_relaxed);
}

std::optional<IqPool::ProducerStats> IqPool::producerStats() const noexcept {
    const auto value = impl_->producerSnapshot.read();
    if (!value) {
        return std::nullopt;
    }
    const auto& v = *value;
    return ProducerStats{v[Published], v[PublishedSamples], v[Dropped], v[DroppedSamples],
                         v[Invalid], v[OutOfOrder], v[Limit], v[RailHits], v[KnownRails]};
}

std::optional<IqPool::ConsumerStats> IqPool::consumerStats(Handle handle) const noexcept {
    if (!handle.ticket || handle.slot >= impl_->config.maxConsumers) {
        return std::nullopt;
    }
    const auto& worker = impl_->workers[handle.slot];
    if (worker.ticket.load() != handle.ticket) {
        return std::nullopt;
    }
    const auto value = worker.snapshot.read();
    const auto overdueAt = worker.overdueAt.load(std::memory_order_acquire);
    if (!value || worker.ticket.load() != handle.ticket) {
        return std::nullopt;
    }
    const auto& v = *value;
    const bool overdue = overdueAt && ns(Clock::now().time_since_epoch()) > overdueAt;
    return ConsumerStats{v[Blocks], v[Samples], v[Skipped], v[KnownSkippedSamples],
                         v[SkipsUnknown], v[Gaps], v[MissingSamples], v[UnlocatedGaps],
                         v[MaxLag], v[MaxLease], v[LongLeases], overdue, v[Failures],
                         v[CpuKnown] ? std::optional<uint64_t>{v[CpuNs]} : std::nullopt};
}

std::optional<IqPool::StopStats> IqPool::stopStats() const noexcept {
    const auto value = impl_->stopSnapshot.read();
    if (!value) {
        return std::nullopt;
    }
    return StopStats{(*value)[Waits], (*value)[Timeouts], (*value)[MaxWait]};
}

#ifdef SDR_IQ_POOL_TESTING
uint32_t IqPool::freeSlotsForTest() const {
    std::lock_guard<std::timed_mutex> control(impl_->control);
    uint32_t free = 0;
    for (uint32_t i = 0; i < impl_->config.maxConsumers; ++i)
        if (!impl_->workers[i].thread.joinable()) ++free;
    return free;
}

IqPool::WaitCounts IqPool::waitCountsForTest(Handle handle) const noexcept {
    const auto& worker = impl_->workers[handle.slot];
    return {worker.parks.load(std::memory_order_relaxed),
            worker.wakes.load(std::memory_order_relaxed),
            worker.mismatches.load(std::memory_order_relaxed)};
}

void IqPool::setBeforeWaitForTest(void (*hook)(void*), void* context) noexcept {
    impl_->beforeWait = hook;
    impl_->beforeWaitContext = context;
}

void IqPool::pinSlotsForTest(bool pin) noexcept {
    for (uint32_t i = 0; i < impl_->config.slots; ++i) {
        auto& state = impl_->slots[i].state;
        if (pin) {
            state.fetch_add(1, std::memory_order_acq_rel);
        } else {
            state.fetch_sub(1, std::memory_order_acq_rel);
        }
    }
}
#endif

}  // namespace sdr
