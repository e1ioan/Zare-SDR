#pragma once

#include "iq_types.h"

namespace sdr {

struct ConsumerSpec {
    enum class Kind { FullSpan, Channel, Wide };
    Kind kind = Kind::FullSpan;
    int64_t channelHz = 0;   // absolute, Channel only
    float bandwidthHz = 0;   // Channel only
    uint32_t outputRate = 0;  // Channel only
    uint32_t minRate = 0;     // Wide only
};

class IqConsumer {
public:
    virtual ~IqConsumer() = default;
    virtual ConsumerSpec spec() const = 0;
    // All three callbacks run on this consumer's worker. The samples and meta
    // references are borrowed through the call only. Copy any retained data.
    virtual void process(const cf32* samples, const BlockMeta& meta) = 0;
    virtual void gap(const IqGap&) {}
    virtual void reconfigure(const BlockMeta&) {}
};

}  // namespace sdr
