// SPDX-License-Identifier: GPL-3.0-or-later
#include "ssdv_assembler.h"
#include "../ssdv/vendor/ssdv.h"
#include <algorithm>
#include <stdexcept>

namespace sdr::balloon {
SsdvAssembler::SsdvAssembler(Limits limits, size_t packetLength) : limits_(limits), packetLength_(packetLength) {
    // NORMAL packets require header + CRC + RS parity plus at least one payload byte.
    if (packetLength < 52 || packetLength > 256) throw std::invalid_argument("SSDV packet length must be 52..256");
    if (!limits.images || limits.images > 16 || !limits.packetsPerImage ||
        limits.packetsPerImage > 65535 || limits.jpegBytes < 1024 ||
        limits.jpegBytes > 32 * 1024 * 1024 || !limits.maxDimension ||
        limits.maxDimension > 4080 || !limits.maxPixels || limits.maxPixels > 4080 * 4080)
        throw std::invalid_argument("Invalid SSDV resource budget");
}
void SsdvAssembler::beginSession(uint64_t session) {
    if (session_ == session) throw std::invalid_argument("Session token must change");
    images_.clear(); lastAccepted_.reset(); counters_ = {}; session_ = session; closed_ = false;
}
bool SsdvAssembler::release(uint32_t callsign, uint8_t imageId) {
    return images_.erase({callsign, imageId}) != 0;
}
void SsdvAssembler::recount(Image& image) {
    auto& info = image.info;
    info.uniquePackets = image.packets.size();
    const size_t highest = image.packets.rbegin()->first;
    info.observedGaps = highest + 1 - info.uniquePackets;
    // Completeness is only established by snapshot after successful reconstruction.
}
Admission SsdvAssembler::accept(const uint8_t* bytes, size_t size, Observation observation) {
    if (!session_ || *session_ != observation.session || closed_) {
        ++counters_.stale; return Admission::Stale;
    }
    if (!bytes || size != packetLength_) { ++counters_.invalid; return Admission::Invalid; }
    std::vector<uint8_t> packet(bytes, bytes + size);
    int corrections = 0;
    // Upstream repairs NORMAL RS packets before its final CRC and header checks.
    // Never use an uncorrected CRC/type/header as the admission gate.
    if (ssdv_dec_is_packet(packet.data(), packetLength_, &corrections) != SSDV_OK) {
        ++counters_.invalid; return Admission::Invalid;
    }
    ssdv_packet_info_t header{};
    ssdv_dec_header(&header, packet.data());
    const uint32_t pixels = uint32_t(header.width) * header.height;
    const uint32_t mcus = (header.width / 16u) * (header.height / 16u) *
        (header.mcu_mode == 3 ? 4u : header.mcu_mode == 0 ? 1u : 2u);
    if (header.width > limits_.maxDimension || header.height > limits_.maxDimension ||
        pixels > limits_.maxPixels || mcus > 65535 || header.packet_id >= limits_.packetsPerImage) {
        ++counters_.limits; return Admission::Limit;
    }
    const Key key{header.callsign, header.image_id};
    auto found = images_.find(key);
    if (found == images_.end()) {
        for (const auto& entry : images_) {
            const auto& active = entry.second.info;
            const auto distance = uint8_t(header.image_id - active.imageId);
            if (active.callsign == header.callsign && !active.finalized && distance >= 128) {
                ++counters_.stale; return Admission::Stale;
            }
        }
        // Serial-number arithmetic: 255 -> 0 is forward. A distance of 128 is
        // ambiguous, and older IDs must not supersede the current image.
        for (auto& entry : images_) {
            auto& previous = entry.second.info;
            const auto distance = uint8_t(header.image_id - previous.imageId);
            if (previous.callsign == header.callsign && !previous.finalized &&
                distance > 0 && distance < 128) {
                previous.finalized = true;
                if (previous.state == State::Receiving) previous.state = State::Partial;
            }
        }
        // If full, host can now save/release finalized images and retry this packet.
        if (images_.size() >= limits_.images) { ++counters_.limits; return Admission::Limit; }
        Image image{};
        image.info.callsign = header.callsign; image.info.imageId = header.image_id;
        image.info.callsignText = header.callsign_s;
        image.info.width = header.width; image.info.height = header.height;
        image.info.totalMcus = mcus;
        image.info.first = image.info.last = observation;
        image.type = header.type; image.quality = header.quality; image.mcuMode = header.mcu_mode;
        found = images_.emplace(key, std::move(image)).first;
    }
    auto& image = found->second;
    auto& info = image.info;
    if (info.finalized) { ++counters_.stale; return Admission::Stale; }
    const auto previous = image.packets.find(header.packet_id);
    // RS parity is not CRC-covered; compare meaningful header/payload/CRC only.
    const size_t meaningful = header.type == SSDV_TYPE_NORMAL ? packetLength_ - 32 : packetLength_;
    const bool collision = previous != image.packets.end() &&
        !std::equal(packet.begin(), packet.begin() + meaningful, previous->second.begin());
    if (info.state == State::Conflict || info.width != header.width || info.height != header.height ||
        image.type != header.type || image.quality != header.quality || image.mcuMode != header.mcu_mode ||
        collision || (info.totalPackets && (header.packet_id >= *info.totalPackets ||
            (header.eoi && size_t(header.packet_id) + 1 != *info.totalPackets))) ||
        (header.eoi && !image.packets.empty() && image.packets.rbegin()->first > header.packet_id)) {
        info.state = State::Conflict;
        ++counters_.conflicts; return Admission::Conflict;
    }
    if (previous != image.packets.end()) {
        ++counters_.duplicates; ++info.duplicates; return Admission::Duplicate;
    }
    if (image.packets.size() >= limits_.packetsPerImage) {
        ++counters_.limits; return Admission::Limit;
    }
    image.packets.emplace(header.packet_id, packet);
    info.last = observation;
    if (header.mcu_id != 0xffff) info.highestMcu = std::max(info.highestMcu, uint32_t(header.mcu_id));
    if (header.eoi) info.totalPackets = size_t(header.packet_id) + 1;
    if (corrections > 0) {
        ++counters_.correctedPackets; counters_.correctedSymbols += corrections;
        ++info.correctedPackets; info.correctedSymbols += corrections;
    }
    ++counters_.accepted;
    recount(image);
    lastAccepted_ = key;
    return Admission::Accepted;
}
void SsdvAssembler::finish() {
    closed_ = true;
    for (auto& pair : images_) {
        pair.second.info.finalized = true;
        if (pair.second.info.state == State::Receiving) pair.second.info.state = State::Partial;
    }
}
void SsdvAssembler::expireBefore(uint64_t sample) {
    for(auto& entry: images_) {
        auto& info=entry.second.info;
        if(!info.finalized && info.last.sample < sample) {
            info.finalized=true;
            if(info.state==State::Receiving || info.state==State::Partial) info.state=State::Expired;
        }
    }
}
void SsdvAssembler::expire() {
    closed_ = true;
    for (auto& pair : images_) {
        pair.second.info.finalized = true;
        if (pair.second.info.state == State::Receiving || pair.second.info.state == State::Partial)
            pair.second.info.state = State::Expired;
    }
}
std::vector<ImageInfo> SsdvAssembler::images() const {
    std::vector<ImageInfo> result;
    for (const auto& pair : images_) result.push_back(pair.second.info);
    return result;
}
size_t SsdvAssembler::storedPacketBytes() const {
    size_t size = 0;
    for (const auto& pair : images_) size += pair.second.packets.size() * packetLength_;
    return size;
}
Snapshot SsdvAssembler::snapshot(uint32_t callsign, uint8_t imageId) const {
    const auto found = images_.find({callsign, imageId});
    if (found == images_.end()) throw std::out_of_range("Unknown SSDV image");
    const auto& image = found->second;
    Snapshot result{image.info, {}, false};
    if (image.info.state == State::Conflict) return result;
    // Allow concealment overhead without allocating an Android pixel bitmap.
    // Reuse scratch between snapshots. Rebuild from packets if a conservative
    // estimate proves too small; the hard JPEG budget never changes.
    const size_t mcus = size_t(image.info.width / 16) * (image.info.height / 16) *
        (image.mcuMode == 3 ? 4 : image.mcuMode == 0 ? 1 : 2);
    const size_t estimate = std::min(limits_.jpegBytes,
        size_t(1024) + image.packets.size() * 512 + mcus * 16);
    if (jpegScratch_.size() < estimate) jpegScratch_.resize(estimate);
    for (;;) {
        ssdv_t decoder{};
        ssdv_dec_init(&decoder, packetLength_);
        ssdv_dec_set_buffer(&decoder, jpegScratch_.data(), jpegScratch_.size());
        std::optional<size_t> reachedEndAt;
        bool overflow = false;
        for (const auto& pair : image.packets) {
            auto packet = pair.second;
            const int status = ssdv_dec_feed(&decoder, packet.data());
            if (status == SSDV_ERROR) { result.info.state = State::Partial; return result; }
            if (status == SSDV_BUFFER_FULL || decoder.output_failed) { overflow = true; break; }
            if (status == SSDV_OK) { reachedEndAt = pair.first; break; }
        }
        uint8_t* jpeg = nullptr;
        size_t bytes = 0;
        if (!overflow) overflow = ssdv_dec_get_jpeg(&decoder, &jpeg, &bytes) != SSDV_OK;
        if (overflow) {
            if (jpegScratch_.size() == limits_.jpegBytes) {
                result.info.state = State::Partial; return result;
            }
            jpegScratch_.resize(std::min(limits_.jpegBytes, jpegScratch_.size() * 2));
            continue;
        }
        if (bytes > jpegScratch_.size()) throw std::logic_error("SSDV output escaped budget");
        result.jpeg.assign(jpegScratch_.begin(), jpegScratch_.begin() + bytes);
        result.decoded = true;
        if (reachedEndAt && result.info.totalPackets &&
            *reachedEndAt + 1 == *result.info.totalPackets &&
            result.info.uniquePackets == *result.info.totalPackets && result.info.observedGaps == 0)
            result.info.state = State::Complete;
        return result;
    }
}
}

namespace sdr::balloon {
std::optional<ImageInfo> SsdvAssembler::lastAccepted() const {
 if (!lastAccepted_) return {};
 const auto it=images_.find(*lastAccepted_);
 return it==images_.end()?std::nullopt:std::optional<ImageInfo>(it->second.info);
}
}
