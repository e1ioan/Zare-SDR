// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once
#include <array>
#include <complex>
#include <cstddef>
#include <cstdint>
#include <memory>
#include <vector>
#include "../common/complex_rate_converter.h"
extern "C" {
#include "vendor/fsk.h"
}
#include "../balloon/modem_types.h"
namespace sdr::balloon {
// Bounded protocol-only deframer. Soft symbol sign follows upstream: negative=1.
class WenetFramer {
public:
    explicit WenetFramer(WenetProfile profile);
    bool push(float soft, WenetPacket& packet, WenetStats& stats);
    void reset();
    size_t pendingSymbols() const { return collected_; }
private:
    WenetProfile profile_;
    uint64_t shift_=0;
    size_t seen_=0, collected_=0;
    bool collecting_=false;
    std::array<double,3230> symbols_{};
    std::array<double,2580> code_{};
    std::array<float,2580> llr_{};
    std::array<uint8_t,2580> bits_{};
    std::array<uint8_t,516> parity_{};
    std::vector<std::max_align_t> workspace_;
    bool decode(WenetPacket& packet, WenetStats& stats);
};
// One worker, normalized complex IQ only. No IO, no polling, no per-push heap
// allocation. The later pool adapter owns source/revision/epoch publication gates.
class WenetModem {
public:
    explicit WenetModem(WenetConfig config);
    void push(const std::complex<float>* iq, size_t count, uint64_t firstSample);
    bool pop(WenetPacket& packet);
    void gap(uint64_t nextSample);
    void finish(); // no fabricated IQ; drains queued verified packets once
    void cancel(); // discards output, is not EOF
    const WenetStats& stats() const { return stats_; }
    uint32_t processingRate() const { return processingRate_; }
    static uint32_t rate(WenetProfile p);
    static double passband(WenetProfile p);
private:
    WenetConfig config_;
    uint32_t processingRate_;
    rate_conversion::Converter<std::complex<float>> converter_;
    std::unique_ptr<FSK, void(*)(FSK*)> fsk_;
    WenetFramer framer_;
    WenetStats stats_;
    std::array<COMP,500> input_{};
    std::array<float,48> soft_{};
    size_t inputCount_=0;
    uint64_t nextSample_=0, lastPacketSample_=0;
    bool haveClock_=false, havePacket_=false, closed_=false;
    std::complex<double> tunePhase_{1,0}, tuneStep_, shiftPhase_{1,0}, shiftStep_;
    std::array<WenetPacket,16> queue_{};
    size_t head_=0, size_=0;
    void resetDsp();
};
}
