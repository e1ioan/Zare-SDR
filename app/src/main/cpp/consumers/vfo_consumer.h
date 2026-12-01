#pragma once

#include "am_consumer.h"
#include "output_signal.h"

namespace sdr {

enum class VfoMode { Am, Nfm, Usb, Lsb, Wfm };

struct VfoSettings {
    VfoMode mode = VfoMode::Am;
    double offsetHz = 0;
    uint32_t bandwidthHz = 10000;
    bool agc = true; // AM/SSB only
    float squelchDbfs = -120;
};

using VfoPcmBlock = AmPcmBlock;
using VfoConsumerStats = AmConsumerStats;
inline constexpr uint32_t kVfoPcmRate = kAmPcmRate;

inline constexpr uint32_t kVfoMpxMax = 4096;
struct VfoMpxBlock {
    StreamBoundary boundary;
    uint32_t generation = 0;
    uint64_t revision = 0;
    uint64_t first = 0;
    uint32_t count = 0;
    std::array<float, kVfoMpxMax> samples{};
};

class VfoConsumer final : public IqConsumer {
public:
    // Construct off the producer/worker thread. One registration per channel.
    VfoConsumer(int64_t initialChannelHz, uint32_t generation, VfoSettings settings,
                uint32_t pcmQueueBlocks = kAmQueueBlocks, uint32_t sourceRate = 0);
    ~VfoConsumer() override;
    ConsumerSpec spec() const override;
    void process(const cf32* samples, const BlockMeta& meta) override;
    void gap(const IqGap& gap) override;
    void reconfigure(const BlockMeta& meta) override;

    // One control owner. Initial revision is 1; 0 means rejected.
    uint64_t configure(uint32_t generation, VfoSettings settings);
    // Session-authorized NCO change only: same generation/revision/mode/filter, no reset.
    bool trackOffset(uint32_t generation, uint64_t revision, double offsetHz);
    // One reader. Use the requested mode's revision and check epoch again
    // before publishing a copied block beyond the VFO.
    bool read(uint32_t generation, uint64_t minRevision, VfoPcmBlock& out);
    bool readMpx(uint32_t generation, uint64_t minRevision, VfoMpxBlock& out);
    uint64_t mpxDrops() const;
    OutputSignal& outputSignal();
    uint64_t epoch() const;
    VfoConsumerStats stats() const;

private:
    friend class AmConsumer;
    VfoConsumer(int64_t initialChannelHz, uint32_t generation, VfoSettings settings,
                uint32_t pcmQueueBlocks, uint32_t sourceRate, bool amOnly);
    struct Impl;
    std::unique_ptr<Impl> impl_;
};

}  // namespace sdr
