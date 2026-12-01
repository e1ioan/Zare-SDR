// SPDX-License-Identifier: GPL-3.0-or-later
#include "acquisition_modes.h"
#include "packet_stream.h"
#include "core/device/rsp1b/Rsp1bCalc.h"
#include <cassert>
#include <iostream>
#include <memory>
#include <vector>

using namespace zare::rsp;
namespace {
void putBits(uint8_t* bytes, size_t offset, unsigned width, int value) {
    for (unsigned bit = 0; bit < width; ++bit)
        if ((uint32_t(value) >> bit) & 1u) bytes[(offset + bit) / 8] |= uint8_t(1u << ((offset + bit) % 8));
}
int testValue(unsigned bits, size_t n) {
    const int half = 1 << (bits - 1);
    if (n % 7 == 0) return -half;
    if (n % 7 == 1) return half - 1;
    return static_cast<int>((137 * n + 61) % (2 * half)) - half;
}
struct Payload {
    std::array<uint8_t, 1024> bytes{};
    std::vector<int16_t> words;
};
Payload encode(unsigned bits, size_t spp) {
    Payload packet;
    for (size_t k = 0; k < spp * 2; ++k) {
        const int value = testValue(bits, k);
        uint8_t* p = packet.bytes.data() + 16;
        int scale = 1 << (16 - bits);
        if (bits == 10) {
            p += 164 * (k / 128);
            const size_t inBlock = k % 128;
            const unsigned group = inBlock / 8, exponent = group % 4;
            putBits(p, inBlock * 10, 10, value);
            putBits(p + 160, group * 2, 2, exponent);
            scale >>= (exponent == 0 ? 2 : exponent == 1 ? 1 : 0);
        } else {
            putBits(p, k * (bits == 14 ? 16 : bits), bits, value);
        }
        packet.words.push_back(static_cast<int16_t>(value * scale));
    }
    return packet;
}
void run(const AcquisitionMode& mode, unsigned bits, uint32_t spp) {
    namespace hw = sdrplay::device::rsp1b;
    hw::FsState fs;
    hw::AdcPll pll;
    assert(hw::fsState(mode.rate, false, true, fs) == 0 && fs.alt == 3 && fs.spp == int(spp));
    assert(hw::adcPll(mode.rate, 0, fs.D, fs.V, 0, pll) == 0);
    assert((fs.reg7 & hw::kPktFmtCodingMask) ==
           (bits == 14 ? hw::kPktFmtWord16 : bits == 12 ? hw::kPktFmtPacked12 : hw::kPktFmtPacked10Exp));
    assert(sdrplay::dsp::samplesPerPacket(mode.wireFormat) == int(spp));
    auto payload = encode(bits, spp);
    auto stream = std::make_unique<PacketStream>();
    stream->setFormat(mode.wireFormat);
    std::vector<uint8_t> usb(512, 0x72);
    uint32_t sn = 0xfffffe00u;
    for (unsigned n = 0; n < 70; ++n, sn += spp) {
        if (n == 40) sn += 19;
        for (int b = 0; b < 4; ++b) payload.bytes[b] = uint8_t(sn >> (8*b));
        payload.bytes[5] = n & 1 ? 0x20 : 0;
        usb.insert(usb.end(), payload.bytes.begin(), payload.bytes.end());
    }
    for (size_t at = 0; at < usb.size(); at += 509)
        stream->feed(usb.data() + at, std::min<size_t>(509, usb.size()-at));
    Block block;
    size_t packets = 0;
    while (stream->read(block)) {
        assert(block.count && block.count <= maxComplex && block.count % spp == 0);
        assert(block.first == packets * spp + (packets >= 40 ? 19 : 0));
        assert(bool(block.flags & CounterGap) == (packets == 40));
        for (size_t k = 0; k < block.count * 2; ++k) {
            auto expected = uint16_t(payload.words[k % (2 * spp)]);
            assert(block.bytes[k*2] == uint8_t(expected) && block.bytes[k*2+1] == uint8_t(expected >> 8));
        }
        for (size_t i = 0; i < block.count / spp; ++i)
            assert(block.toggles[i] == ((packets + i) % 2 ? 0x20 : 0));
        packets += block.count / spp;
    }
    assert(packets == 70 && stream->stats().counterGapSamples == 19 && stream->stats().alignmentBytes == 512);
    stream->restart(true);
    for (unsigned n = 0; n < queuePackets + 3; ++n, sn += spp) {
        for (unsigned b = 0; b < 4; ++b) payload.bytes[b] = uint8_t(sn >> (8*b));
        stream->feed(payload.bytes.data(), payload.bytes.size());
    }
    assert(stream->stats().droppedSamples == 3*spp && stream->stats().overflowEvents == 3);
    stream->restart(true);
    assert(stream->stats().discardedSamples == queuePackets*spp);
    std::cout << "PASS " << mode.rate << " S/s, " << bits << "-bit wire, " << spp << " samples/packet\n";
}
}
int main() {
    run(acquisitionMode(2'000'000), 14, 252);
    run(acquisitionMode(2'048'000), 12, 336);
    run(acquisitionMode(5'120'000), 14, 252);
    run(acquisitionMode(6'144'000), 12, 336);
    run(acquisitionMode(8'192'000), 10, 384);
}
