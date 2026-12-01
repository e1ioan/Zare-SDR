#pragma once
#include <array>
#include <cstdint>
namespace sdr::balloon {
enum class WenetProfile { Classic, V2, Horus, Auto };
struct WenetConfig {
    WenetProfile profile;
    uint32_t inputRate;
    double offsetHz = 0; // listening frequency minus source center
    double usableBandwidthHz = 0; // full source usable bandwidth, never guessed
};
struct WenetPacket {
    std::array<uint8_t,256> bytes;
    uint64_t throughSample; // exclusive input sample fence of demod block; NOT packet start
    uint32_t correctedBits;
};
struct WenetStats {
    uint64_t syncs=0, candidates=0, packets=0, fecFailures=0, crcFailures=0;
    uint64_t correctedPackets=0, correctedBits=0, gaps=0, outputDrops=0, invalidInput=0;
    uint64_t parityUnconverged=0; // CRC-valid accepted payloads with unresolved final parity
    uint64_t eofDiscardedSamples=0, eofDiscardedSymbols=0;
    double offsetEstimateHz=0, ebNoEstimateDb=0;
    bool locked=false, finished=false;
};
}
