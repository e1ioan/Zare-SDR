// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once
#include <array>
#include <cstdint>
#include <deque>
#include <optional>
#include <string>
#include <vector>

namespace zare {
enum class DmrDataKind { Packet, Message, Unsupported, LocationReport, Unverified };
enum class DmrDataProtection { Unknown, Clear, Protected };
enum class DmrDataFormat { Unknown, Ipv4, MotorolaTms, EtsiUdpText, BaofengHSms, NmeaRmc };
enum class DmrDataReason { None, PacketFormat, Service, Coding, Fragmentation, Application, Protected, FecFailed, HeaderCrcFailed, PacketCrcFailed };
// Validation bits: header CRC16, packet CRC32, IPv4 checksum, UDP checksum, NMEA checksum (16).
struct DmrDataEvent {
    DmrDataKind kind=DmrDataKind::Unsupported;
    DmrDataProtection protection=DmrDataProtection::Unknown;
    DmrDataFormat format=DmrDataFormat::Unknown;
    DmrDataReason reason=DmrDataReason::None;
    uint64_t firstSample=0, lastSample=0; // observed burst ends on ORIGINAL 48 kHz grid
    uint32_t source=0, destination=0;
    int slot=0, color=-1, inputKind=-1, dpf=-1, sap=-1;
    bool slotKnown=false, group=false, addressesKnown=false, duplicate=false;
    unsigned validation=0;
    int ipId=-1, messageSequence=-1;
    std::optional<int64_t> transmittedUtcMillis; // absent for current text profiles; never reception time
    std::string text; // decoded received text, or labeled hex for an opaque complete CRC-valid packet
    std::vector<uint8_t> payload; // verified packet bytes, or separate review bytes (max1524, including failed packet CRC)
};
struct DmrDataStats {
    uint64_t headers=0, fecFailures=0, headerCrcFailures=0, packetCrcFailures=0;
    uint64_t malformed=0, sequenceFailures=0, incomplete=0, timeouts=0;
    uint64_t unsupported=0, packets=0, messages=0, duplicates=0, outputDrops=0;
    uint64_t discardedEvents=0;
};

// Original implementation; no device, UI, filesystem, voice key or call-journal access.
// Unconfirmed single-fragment rate-1/2 IP/compressed UDP and narrow DD0 short data.
class DmrDataDecoder {
public:
    static constexpr size_t MaxBlocks=127, Capacity=32;
    static constexpr uint64_t GapTimeout=48000, AssemblyTimeout=480000;
    void showUnverified(bool value) {reviewEnabled=value;if(!value)review.clear();}
    std::vector<DmrDataEvent> drainUnverified() {std::vector<DmrDataEvent> out(review.begin(),review.end());review.clear();return out;}
    void accept(const uint8_t (&air)[196], int type, int slot, int color,
                int inputKind, uint64_t sample);
    void tick(uint64_t sample);
    void reset(); // discards incomplete and queued results, retains diagnostic totals
    void finish(); // discards incomplete; completed events remain drainable
    std::vector<DmrDataEvent> drain();
    const DmrDataStats& stats() const { return counters; }
private:
    struct Assembly {
        bool active=false;
        DmrDataEvent meta;
        size_t blocks=0, received=0, padding=0;
        std::array<uint8_t,MaxBlocks*12> bytes{};
    };
    struct Recent { bool valid=false; DmrDataEvent event; };
    std::array<Assembly,2> assemblies{};
    std::array<Recent,8> recent{};
    size_t recentWrite=0;
    std::deque<DmrDataEvent> output;
    DmrDataStats counters;
    bool reviewEnabled=false;
    std::deque<DmrDataEvent> review;
    void unverified(DmrDataEvent event) {if(!reviewEnabled)return;if(review.size()==Capacity)review.pop_front();review.push_back(std::move(event));}
    bool haveClock=false;
    uint64_t lastClock=0;
    int lastInputKind=-1;
    void discard(Assembly& a);
    void emit(DmrDataEvent event);
    void complete(Assembly& a);
};
}
