#pragma once

#include "../pool/consumer.h"
#include "../spectrum.h"
#include "stream_boundary.h"
#include <memory>

namespace sdr {

struct SpectrumFrame {
    uint64_t sequence = 0;
    uint32_t generation = 0;
    int64_t centerHz = 0;
    uint32_t sampleRate = 0;
    SampleRange source{};
    StreamBoundary boundary;
    uint32_t windows = 0;
    double effectiveAverages = 0;
    std::array<float, FFT_SIZE> dbfs{};
};

struct SpectrumConsumerStats {
    uint64_t windowsComputed;
    uint64_t windowsThrottled;
    uint64_t framesPublished;
    uint64_t publicationBusy;
    uint64_t poolSkippedBlocks;
    uint64_t gaps;
    uint64_t unlocatedGaps;
};

class SpectrumConsumer final : public IqConsumer {
public:
    SpectrumConsumer();
    ~SpectrumConsumer() override;
    ConsumerSpec spec() const override;
    void process(const cf32* samples, const BlockMeta& meta) override;
    void gap(const IqGap& gap) override;
    void reconfigure(const BlockMeta& meta) override;

    // Single display reader. Copies the latest frame if it is new and current.
    // False leaves the previous display alone. The caller owns the copied frame.
    bool readLatest(uint32_t generation, uint64_t afterSequence, SpectrumFrame& out) const;
    uint64_t epoch() const;
    SpectrumConsumerStats stats() const;

private:
    struct Impl;
    std::unique_ptr<Impl> impl_;
};

}  // namespace sdr
