// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once
#include "core/dsp/Packet.h"
#include <array>
#include <algorithm>
#include <atomic>
#include <chrono>
#include <cstdint>
#include <cstring>
#include <stdexcept>

namespace zare::rsp {
constexpr size_t packetBytes = 1024, samplesPerPacket = 252; // samples per word-format packet
constexpr size_t queuePackets = 512, blockPackets = 16, maxComplex = blockPackets * samplesPerPacket;
enum Flags : uint32_t { Start = 1, CounterGap = 2, UnknownGap = 4, QueueGap = 8, Reconfigured = 16 };
inline uint32_t le32(const uint8_t* p) {
    return uint32_t(p[0]) | uint32_t(p[1]) << 8 | uint32_t(p[2]) << 16 | uint32_t(p[3]) << 24;
}
struct Packet {
    std::array<uint8_t, packetBytes> bytes{};
    uint64_t first = 0;
    uint32_t flags = 0;
};
struct Block {
    std::array<uint8_t, maxComplex * 4> bytes{};
    // Original per-packet toggle bits (header byte 5); never part of delivered IQ.
    std::array<uint8_t, blockPackets> toggles{};
    uint64_t first = 0;
    uint32_t flags = 0, count = 0;
};
struct PacketStats {
    uint64_t packets, queued, droppedSamples, overflowEvents, counterGapSamples;
    uint64_t unknownGaps, malformed, alignmentBytes, discardedSamples, highWater, processingNs;
    uint64_t counterGapEvents, counterGapsWithinTransfer, unknownCounterJumps, lastCounterGap;
};

// One USB producer, one acquisition consumer. No allocations, disk, JNI or DSP in feed().
// Stop/restart requires the producer joined and consumer idle. Queue capacity is fixed.
class PacketStream {
public:
    explicit PacketStream(uint64_t firstIndex = 0) : next_(firstIndex) {}
    // Set once before the USB pump starts. A rate change creates a new source.
    void setFormat(sdrplay::dsp::PacketFormat format) {
        using Format = sdrplay::dsp::PacketFormat;
        if (format != Format::Iq14x252 && format != Format::Iq12x336 && format != Format::Iq10x384)
            throw std::invalid_argument("Unsupported RSP IQ packet format");
        format_ = format;
        spp_ = sdrplay::dsp::samplesPerPacket(format);
    }
    uint32_t packetSamples() const { return spp_; }
    void restart(bool reconfigured = false) {
        const auto h = head_.load();
        discarded_.fetch_add((h - tail_.load()) * spp_);
        tail_.store(h);
        filled_ = 0; aligned_ = false; haveCounter_ = false;
        pendingFlags_ = Start | (reconfigured ? Reconfigured | UnknownGap : 0);
        if (reconfigured) unknown_.fetch_add(1);
        // Indices never restart within this object. Unknown intervals have no guessed length.
    }
    void feed(const uint8_t* data, size_t n) {
        const auto t0 = std::chrono::steady_clock::now();
        if (!data && n) { malformed_.fetch_add(1); return; }
        const size_t transferBytes = n;
        bool previousPacketInTransfer = false;
        while (n) {
            const size_t target = aligned_ ? packetBytes : sync_.size();
            const size_t take = n < target - filled_ ? n : target - filled_;
            std::memcpy(sync_.data() + filled_, data, take);
            filled_ += take; data += take; n -= take;
            if (filled_ < target) continue;
            if (!aligned_) {
                // Bulk endpoints may start at 0 or half a 1024-byte bridge packet.
                // Demand three consecutive counters at the programmed packet stride.
                size_t offset = sync_.size();
                for (size_t off : {size_t(0), size_t(512)}) {
                    uint32_t a = le32(sync_.data() + off), b = le32(sync_.data() + off + 1024);
                    uint32_t c = le32(sync_.data() + off + 2048);
                    if (b - a == spp_ && c - b == spp_) { offset = off; break; }
                }
                if (offset == sync_.size()) {
                    // No safe alignment: keep the last 3072 bytes and try the next 512.
                    // Initial capture is explicitly unknown until synchronization succeeds.
                    std::memmove(sync_.data(), sync_.data() + 512, sync_.size() - 512);
                    filled_ -= 512; alignment_.fetch_add(512); malformed_.fetch_add(1);
                    continue;
                }
                alignment_.fetch_add(offset);
                size_t at = offset;
                const size_t transferStart = filled_ - std::min(filled_, transferBytes - n);
                for (; at + packetBytes <= filled_; at += packetBytes) {
                    const bool inTransfer = at >= transferStart;
                    accept(sync_.data() + at, previousPacketInTransfer && inTransfer);
                    previousPacketInTransfer = inTransfer;
                }
                filled_ -= at;
                if (filled_) std::memmove(sync_.data(), sync_.data() + at, filled_);
                aligned_ = true;
            } else {
                // A packet may have started in the preceding USB completion.
                const bool inTransfer = transferBytes - n >= packetBytes;
                accept(sync_.data(), previousPacketInTransfer && inTransfer);
                previousPacketInTransfer = inTransfer;
                filled_ = 0;
            }
        }
        processingNs_.fetch_add(std::chrono::duration_cast<std::chrono::nanoseconds>(
            std::chrono::steady_clock::now() - t0).count());
    }
    bool popPacket(Packet& out) {
        const auto t = tail_.load(std::memory_order_relaxed);
        if (t == head_.load(std::memory_order_acquire)) return false;
        out = queue_[t % queuePackets];
        tail_.store(t + 1, std::memory_order_release);
        return true;
    }
    bool read(Block& out) {
        out.count = 0; out.flags = 0;
        while (out.count + spp_ <= maxComplex) {
            auto t = tail_.load(std::memory_order_relaxed);
            if (t == head_.load(std::memory_order_acquire)) break;
            const auto& p = queue_[t % queuePackets];
            if (out.count && (p.flags || p.first != out.first + out.count)) break;
            if (!out.count) { out.first = p.first; out.flags = p.flags; }
            out.toggles[out.count / spp_] = p.bytes[5];
            unpack(p, out.bytes.data() + size_t(out.count) * 4);
            out.count += spp_;
            tail_.store(t + 1, std::memory_order_release);
        }
        return out.count != 0;
    }
    PacketStats stats() const {
        const auto t = tail_.load(std::memory_order_acquire);
        const auto h = head_.load(std::memory_order_acquire);
        const auto used = h >= t ? std::min(uint64_t(queuePackets), h - t) : 0;
        return {packets_.load(), used, dropped_.load(), overflows_.load(),
                counterGaps_.load(), unknown_.load(), malformed_.load(), alignment_.load(),
                discarded_.load(), highWater_.load(), processingNs_.load(), counterGapEvents_.load(),
                counterGapsWithinTransfer_.load(), unknownCounterJumps_.load(), lastCounterGap_.load()};
    }
private:
    static void writeWord(uint8_t* dst, uint16_t value) {
        dst[0] = uint8_t(value);
        dst[1] = uint8_t(value >> 8);
    }
    void unpack(const Packet& p, uint8_t* dst) const {
        if (format_ == sdrplay::dsp::PacketFormat::Iq14x252) {
            // Keep the direct interleaved word path for the existing 2.000 and 5.120 modes.
            for (size_t k = 0; k < samplesPerPacket * 2; ++k) {
                const uint8_t* src = p.bytes.data() + 16 + 2 * k;
                const uint16_t word = uint16_t(src[0]) | uint16_t(src[1]) << 8;
                writeWord(dst + 2 * k, uint16_t(word << 2));
            }
            return;
        }
        // OpenRSP handles the 12-bit packing and the block exponents in 10-bit IQ.
        std::array<int16_t, 384> i, q;
        sdrplay::dsp::unpackScalar(format_, p.bytes.data(), i.data(), q.data());
        for (uint32_t k = 0; k < spp_; ++k) {
            writeWord(dst + 4 * k, uint16_t(i[k]));
            writeWord(dst + 4 * k + 2, uint16_t(q[k]));
        }
    }
    void accept(const uint8_t* data, bool sameTransfer) {
        const auto sn = le32(data);
        uint32_t flags = pendingFlags_; pendingFlags_ = 0;
        if (haveCounter_) {
            const uint32_t delta = sn - expected_;
            if (delta && delta < 0x80000000u) {
                next_ += delta; counterGaps_.fetch_add(delta); flags |= CounterGap;
                lastCounterGap_.store((uint64_t(expected_) << 32) | sn);
                if (sameTransfer) counterGapsWithinTransfer_.fetch_add(1);
                counterGapEvents_.fetch_add(1);
            } else if (delta) {
                // Backward/reset or a gap > half a wrap: cannot know its duration.
                unknownCounterJumps_.fetch_add(1);
                unknown_.fetch_add(1); flags |= UnknownGap;
            }
        }
        haveCounter_ = true; expected_ = sn + spp_;
        const uint64_t first = next_; next_ += spp_; packets_.fetch_add(1);
        const auto h = head_.load(std::memory_order_relaxed), t = tail_.load(std::memory_order_acquire);
        if (h - t == queuePackets) {
            dropped_.fetch_add(spp_); overflows_.fetch_add(1);
            pendingFlags_ |= flags | QueueGap; return;
        }
        auto& p = queue_[h % queuePackets];
        std::memcpy(p.bytes.data(), data, packetBytes); p.first = first; p.flags = flags;
        head_.store(h + 1, std::memory_order_release);
        const uint64_t used = h + 1 - t;
        if (used > highWater_.load()) highWater_.store(used);
    }
    std::array<Packet, queuePackets> queue_{};
    sdrplay::dsp::PacketFormat format_ = sdrplay::dsp::PacketFormat::Iq14x252;
    uint32_t spp_ = samplesPerPacket;
    std::array<uint8_t, 3584> sync_{};
    size_t filled_ = 0;
    bool aligned_ = false, haveCounter_ = false;
    uint32_t expected_ = 0, pendingFlags_ = Start;
    uint64_t next_ = 0;
    alignas(64) std::atomic<uint64_t> head_{0}, tail_{0};
    std::atomic<uint64_t> packets_{0}, dropped_{0}, overflows_{0}, counterGaps_{0}, unknown_{0};
    std::atomic<uint64_t> malformed_{0}, alignment_{0}, discarded_{0}, highWater_{0}, processingNs_{0};
    std::atomic<uint64_t> counterGapEvents_{0}, counterGapsWithinTransfer_{0}, unknownCounterJumps_{0};
    std::atomic<uint64_t> lastCounterGap_{0};
};
}
