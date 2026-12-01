// Test transmitter for recorded audio/MPX. Run the production, source-clocked VFO.
#include "app/src/main/cpp/consumers/vfo_consumer.h"
#include "native/common/input_rates.h"
#include <cassert>
#include <cmath>
#include <fstream>
#include <iostream>
#include <vector>
using namespace sdr;
int main(int argc, char** argv) {
    if (argc != 6) return 2;
    const std::string mode(argv[1]);
    const uint32_t rate = std::stoul(argv[2]), audioRate = std::stoul(argv[3]);
    std::ifstream in(argv[4], std::ios::binary | std::ios::ate);
    std::ofstream out(argv[5], std::ios::binary);
    assert(in && out && in.tellg() > 0);
    std::vector<float> source(size_t(in.tellg()) / sizeof(float));
    in.seekg(0);
    in.read(reinterpret_cast<char*>(source.data()), source.size() * sizeof(float));
    const auto demod = mode == "ACARS" ? VfoMode::Am : mode == "RDS" ? VfoMode::Wfm : VfoMode::Nfm;
    const unsigned width = demod == VfoMode::Am ? 10000 : demod == VfoMode::Wfm ? 200000 : 12500;
    constexpr int64_t center = 100000000;
    VfoConsumer vfo(center, 0, {demod, 0, width, false, -120}, 4, rate);
    const auto slice = std::min<uint32_t>(4032, input_rates::blockLimit(rate));
    std::vector<cf32> iq(slice);
    VfoPcmBlock pcm;
    VfoMpxBlock mpx;
    double phase = 0;
    const double step = 2 * std::acos(-1.0) * (demod == VfoMode::Wfm ? 75000 : 2600) / rate;
    // The published SSTV frame ends at the final row. Extra trailing silence is
    // interpreted by its synchronizer as a missing line.
    const auto lead = mode == "SSTV" ? 0U : rate / 20;
    const auto trail = mode == "SSTV" ? uint32_t(rate * .03) : rate / 10;
    const uint64_t samples = uint64_t(source.size()) * rate / audioRate;
    const uint64_t total = lead + samples + trail;
    uint64_t written = 0;
    for (uint64_t at = 0; at < total; at += slice) {
        auto count = uint32_t(std::min<uint64_t>(slice, total - at));
        for (uint32_t j = 0; j < count; ++j) {
            const auto tick = at + j;
            double v = 0;
            if (tick >= lead && tick < lead + samples) {
                const uint64_t numerator = (tick - lead) * audioRate;
                const size_t k = numerator / rate;
                v = source[k] + (source[std::min(k + 1, source.size() - 1)] - source[k]) *
                                 double(numerator % rate) / rate;
            }
            if (demod == VfoMode::Am) iq[j] = {float(.5 + .36 * v), 0.f};
            else {
                phase += step * v;
                iq[j] = {float(.85 * std::cos(phase)), float(.85 * std::sin(phase))};
            }
        }
        vfo.process(iq.data(), {{at, rate, center, 0, false}, count, IqFormat::CF32_LE});
        if (vfo.read(0, 1, pcm) && demod != VfoMode::Wfm) {
            assert(pcm.firstPcm == written);
            out.write(reinterpret_cast<const char*>(pcm.raw.data()), pcm.count * sizeof(float));
            written += pcm.count;
        }
        if (demod == VfoMode::Wfm && vfo.readMpx(0, 1, mpx)) {
            assert(mpx.first == written);
            out.write(reinterpret_cast<const char*>(mpx.samples.data()), mpx.count * sizeof(float));
            written += mpx.count;
        }
    }
    assert(written && out && !vfo.stats().outputDroppedBlocks && !vfo.mpxDrops());
    std::cout << mode << " source=" << rate << " IQ=" << total << " output=" << written << " drops=0\n";
}
