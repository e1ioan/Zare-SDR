// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once
#include <array>
#include <cstddef>
#include <cstdint>
#include <map>
#include <optional>
#include <string>
#include <vector>

namespace sdr::balloon {
// A namespace is an owner-issued source/session/incarnation token, NOT a frequency.
// Call beginSession for a new flight/restart; release saved images before ID reuse. Wire packets alone
// cannot distinguish disjoint packets from two transmissions of the same image ID.
struct Observation {
    uint64_t session, sample;
    int64_t receivedMillis, frequencyHz;
};
struct Limits {
    size_t images = 4, packetsPerImage = 4096, jpegBytes = 8 * 1024 * 1024;
    uint32_t maxDimension = 4080, maxPixels = 4080 * 4080;
};
enum class Admission { Accepted, Duplicate, Invalid, Limit, Conflict, Stale };
enum class State { Receiving, Partial, Complete, Expired, Conflict };
struct Counters {
    uint64_t accepted = 0, duplicates = 0, correctedPackets = 0, correctedSymbols = 0;
    uint64_t invalid = 0, limits = 0, conflicts = 0, stale = 0;
};
struct ImageInfo {
    uint32_t callsign;
    uint8_t imageId;
    std::string callsignText;
    uint16_t width, height;
    uint32_t highestMcu = 0, totalMcus = 0;
    Observation first, last;
    size_t uniquePackets = 0, observedGaps = 0;
    std::optional<size_t> totalPackets; // absent until a validated end packet arrives
    uint64_t duplicates = 0, correctedPackets = 0, correctedSymbols = 0;
    State state = State::Receiving;
    bool finalized = false; // frozen for host snapshot/save/release
};
struct Snapshot { ImageInfo info; std::vector<uint8_t> jpeg; bool decoded = false; };

// Single worker ownership. No acquisition-thread calls: reconstruction allocates
// and runs synchronously on the eventual bounded image worker. No IO, callbacks,
// global state or snapshot queue. Caller coalesces snapshots and gates publication.
class SsdvAssembler {
public:
    explicit SsdvAssembler(Limits limits = {}, size_t packetLength = 256);
    size_t packetLength() const { return packetLength_; }
    void beginSession(uint64_t session);
    Admission accept(const uint8_t* bytes, size_t size, Observation observation);
    std::optional<ImageInfo> lastAccepted() const;
    bool release(uint32_t callsign, uint8_t imageId); // only after host saves snapshot
    size_t scratchCapacity() const { return jpegScratch_.size(); }
    void finish(); // natural EOF: retain verified packets and mark incomplete partial
    void expireBefore(uint64_t sample); // per-image inactivity, retains frozen data for saving
    void expire(); // retain packets, mark incomplete expired; owner saves before reset
    std::vector<ImageInfo> images() const;
    Snapshot snapshot(uint32_t callsign, uint8_t imageId) const;
    const Counters& counters() const { return counters_; }
    size_t storedPacketBytes() const;
private:
    struct Image {
        ImageInfo info;
        uint8_t type, quality, mcuMode;
        std::map<uint16_t, std::vector<uint8_t>> packets;
    };
    using Key = std::pair<uint32_t, uint8_t>;
    Limits limits_;
    size_t packetLength_;
    std::optional<uint64_t> session_;
    bool closed_ = false;
    Counters counters_;
    std::map<Key, Image> images_;
    std::optional<Key> lastAccepted_;
    mutable std::vector<uint8_t> jpegScratch_; // reused by the single image worker
    static void recount(Image& image);
};
}
