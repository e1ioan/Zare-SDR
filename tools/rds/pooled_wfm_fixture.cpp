// Host fixture verifier for the production VFO PCM and independent MPX rings.
#include "app/src/main/cpp/consumers/vfo_consumer.h"
#include "app/src/main/cpp/pool/iq_convert.h"
#include "app/src/main/cpp/wfm.h"

#include <cassert>
#include <fstream>
#include <iostream>
#include <memory>

int main(int argc, char** argv) {
    using namespace sdr;
    if (argc != 5) return 2;
    const auto rate = uint32_t(std::stoul(argv[3]));
    const auto chunk = uint32_t(std::stoul(argv[4]));
    const bool cs16 = rate == 2000000;
    assert(chunk && chunk <= kMaxIqComplex);
    const int stride = cs16 ? 4 : 2;
    std::ifstream in(argv[1], std::ios::binary);
    std::ofstream out(argv[2], std::ios::binary);
    assert(in && out);
    constexpr int64_t center = 100000000;
    VfoConsumer vfo(center, 0, {VfoMode::Wfm, 0, 200000, false, -120}, 2);
    std::unique_ptr<WfmDemodulator> legacy;
    if (!cs16) legacy = std::make_unique<WfmDemodulator>(rate);
    std::vector<uint8_t> iq(chunk * stride);
    std::vector<cf32> cf(chunk);
    std::vector<float> expectedPcm, expectedMpx;
    uint64_t complex = 0, pcm = 0, mpx = 0;
    VfoPcmBlock audio;
    VfoMpxBlock composite;
    for (;;) {
        in.read(reinterpret_cast<char*>(iq.data()), iq.size());
        const auto bytes = in.gcount();
        if (!bytes) break;
        assert(bytes % stride == 0);
        const auto count = uint32_t(bytes / stride);
        const auto converted = cs16 ? convertCs16(iq.data(), bytes, count, cf.data(), cf.size())
                                    : convertCu8(iq.data(), bytes, count, cf.data(), cf.size());
        assert(converted.valid);
        BlockMeta meta{{complex, rate, center, 0, false}, count,
                       cs16 ? IqFormat::CS16_LE : IqFormat::CU8};
        vfo.process(cf.data(), meta);
        const bool havePcm = vfo.read(0, 1, audio);
        const bool haveMpx = vfo.readMpx(0, 1, composite);
        if (legacy) {
            legacy->process(iq.data(), bytes, expectedPcm, &expectedMpx);
            assert(expectedPcm.size() == (havePcm ? audio.count : 0));
            assert(expectedMpx.size() == (haveMpx ? composite.count : 0));
            assert(std::equal(expectedPcm.begin(), expectedPcm.end(), audio.raw.begin()));
            assert(std::equal(expectedMpx.begin(), expectedMpx.end(), composite.samples.begin()));
        }
        if (havePcm) {
            assert(audio.firstPcm == pcm);
            pcm += audio.count;
        }
        if (haveMpx) {
            assert(composite.first == mpx);
            mpx += composite.count;
            out.write(reinterpret_cast<const char*>(composite.samples.data()),
                      composite.count * sizeof(float));
        }
        complex += count;
    }
    assert(complex && mpx == (complex * 256000 + (cs16 ? 240000 : 0)) / rate);
    assert(pcm == mpx / 4 && !vfo.mpxDrops() && !vfo.stats().outputDroppedBlocks);
    // Stall only the MPX reader. PCM must continue and the loss must be visible.
    for (int i = 0; i < 4; ++i) {
        BlockMeta meta{{complex, rate, center, 0, false}, chunk,
                       cs16 ? IqFormat::CS16_LE : IqFormat::CU8};
        vfo.process(cf.data(), meta);
        assert(vfo.read(0, 1, audio));
        complex += chunk;
    }
    assert(vfo.mpxDrops() == 2 && !vfo.stats().outputDroppedBlocks);
    std::cout << rate << " chunk=" << chunk << " MPX=" << mpx << " PCM=" << pcm
              << " and independent MPX overflow passed\n";
}
