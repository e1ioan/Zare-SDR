#pragma once

#include "consumer.h"

#include <chrono>
#include <cstddef>
#include <memory>

namespace sdr {

class IqPool {
public:
    struct Config {
        static constexpr uint32_t kMaxSlots = 512;
        uint32_t slots = 8;
        uint32_t maxComplex = 16384;
        uint32_t maxConsumers = 6;
        uint32_t retainedBlocks = 1;

        // Size for the actual steady-state block length. Shorter blocks
        // are accepted but cover less time per slot.
        static Config forDepth(uint32_t sampleRate, uint32_t blockComplex,
                               std::chrono::milliseconds depth, uint32_t maxConsumers = 6);
    };

    enum class Push { Published, Exhausted, Invalid, OutOfOrder, Limit, Stopped };

    struct Handle {
        uint32_t slot = 0;
        uint64_t ticket = 0;
    };

    enum class AttachStatus {
        Attached, InvalidConsumer, UnsupportedPriority, AlreadyAttached, Full, Stopped,
        TicketLimit, ThreadStartFailed
    };
    struct Attachment {
        AttachStatus status;
        Handle handle{};
    };

    enum class Completion {
        Complete, TimedOut, InvalidHandle, InvalidTimeout, ExitNotificationFailed
    };

    struct ProducerStats {
        uint64_t publishedBlocks;
        uint64_t publishedSamples;
        uint64_t droppedIncomingBlocks;
        uint64_t droppedIncomingSamples;
        uint64_t invalidInputs;
        uint64_t outOfOrderInputs;
        uint64_t limitInputs;
        uint64_t railHits;
        uint64_t samplesWithKnownRails;
    };

    struct ConsumerStats {
        uint64_t blocks;
        uint64_t samples;
        uint64_t skippedBlocks;
        uint64_t knownSkippedSamples;
        uint64_t skipsWithUnknownSampleCount;
        uint64_t gaps;
        uint64_t knownMissingSamples; // union of skips, source gaps and incoming drops
        uint64_t unlocatedGaps;
        uint64_t maxLagBlocks;
        uint64_t maxLeaseNs;
        uint64_t longLeases;          // completed leases longer than four block durations
        bool leaseOverdue;           // in-flight lease past the same threshold
        uint64_t callbackFailures;
        std::optional<uint64_t> workerCpuNs;
    };

    struct StopStats {
        uint64_t waits;
        uint64_t timeouts;
        uint64_t maxWaitNs;
    };

    IqPool();
    explicit IqPool(Config config); // throws invalid_argument for bad bounds
    ~IqPool();                    // final blocking join; producer must be quiescent
    IqPool(const IqPool&) = delete;
    IqPool& operator=(const IqPool&) = delete;

    // Exactly one producer, with caller-owned bytes valid until return. Attach,
    // detach and stop serialize internally, independently of push. A push admitted before stop can finish. Join the
    // producer externally before destruction. See DESIGN.md.
    Push pushCu8(const uint8_t* in, size_t byteCount, uint32_t count,
                 const InputMeta& meta) noexcept;
    Push pushCf32(const uint8_t* in, size_t byteCount, uint32_t count, const InputMeta& meta) noexcept;
    Push pushCs16(const uint8_t* in, size_t byteCount, uint32_t count,
                  const InputMeta& meta, RailDefinition rails = {}) noexcept;

    // Only the default priority (0) is supported. Each consumer object can have
    // one registration. No control reentry from callbacks.
    Attachment attach(std::shared_ptr<IqConsumer> consumer, int priority = 0);
    Completion detach(Handle handle, std::chrono::milliseconds timeout);
    Completion stop(std::chrono::milliseconds timeout);

    // Concurrent, nonblocking coherent snapshots per writer. Empty means busy
    // (or stale/invalid handle for consumerStats). Stop stats group detach/stop.
    // Lifetime sum across all reader attachments, including readers already detached.
    uint64_t skippedReaderBlocks() const noexcept;
    std::optional<ProducerStats> producerStats() const noexcept;
    std::optional<ConsumerStats> consumerStats(Handle handle) const noexcept;
    std::optional<StopStats> stopStats() const noexcept;

private:
    struct Impl;
    std::unique_ptr<Impl> impl_;

#ifdef SDR_IQ_POOL_TESTING
    friend struct IqPoolTestAccess;
    uint32_t freeSlotsForTest() const;
    struct WaitCounts { uint64_t parks, wakes, mismatches; };
    WaitCounts waitCountsForTest(Handle handle) const noexcept;
    void setBeforeWaitForTest(void (*hook)(void*), void* context) noexcept;
    void pinSlotsForTest(bool pin) noexcept;
#endif
};

}  // namespace sdr
