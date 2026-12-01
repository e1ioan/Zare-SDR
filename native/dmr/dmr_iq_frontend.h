// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once
#include <array>
#include <complex>
#include <cstdint>
#include <memory>
#include <optional>
#include <string>

namespace zare {
// Rational original complex-sample coordinate. The fractional part is thirds
// of one complex sample, not a rounded millisecond or playback clock.
struct DmrIqPosition {
    uint64_t sample=0;
    unsigned third=0;
    bool operator==(const DmrIqPosition& p) const { return sample==p.sample && third==p.third; }
};
struct DmrIqSource {
    std::string sourceId, segmentId;
    int sampleRate=0;
    int64_t centerHz=0, channelHz=0;
    std::optional<int64_t> sampleZeroUtcMillis;
    void validate() const;
};
struct DmrDiscriminatorBlock {
    static constexpr size_t Capacity=770;
    std::array<int16_t,Capacity> pcm{};
    uint64_t first=0; // local 48kHz grid ordinal, including skipped FIR startup
    size_t count=0;
};
class DmrIqFrontend {
public:
    static constexpr size_t MaxComplex = 16384;
    explicit DmrIqFrontend(const DmrIqSource& source);
    ~DmrIqFrontend();
    DmrIqFrontend(const DmrIqFrontend&)=delete;
    DmrIqFrontend& operator=(const DmrIqFrontend&)=delete;
    void reset(uint64_t first);
    // Compatibility/plugin adapter: shared normalization then processCf32.
    // It is not a runtime fallback and contains no format-specific DSP.
    DmrDiscriminatorBlock process(const uint8_t* iq,size_t bytes,uint64_t first);
    DmrDiscriminatorBlock processCf32(const std::complex<float>* iq, size_t count, uint64_t first);
    DmrIqPosition position(uint64_t discriminatorSample) const;
private:
    class Impl;
    std::unique_ptr<Impl> impl;
};
// Exact legacy thirds. At 2 MS/s round the fixed fractional delay to
// the nearest third of an original sample. Empty means FIR startup.
std::optional<DmrIqPosition> dmrIqPosition(int rate, uint64_t origin, uint64_t ordinal);
}
