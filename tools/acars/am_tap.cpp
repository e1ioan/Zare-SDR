// Test-only: synthesize AM CU8 from supplied 12 kHz mono recording, then run the
// unmodified production AM frontend. This does not acquire or tune hardware.
#include "am.h"
#include <fstream>
#include <iostream>
#include <iterator>

int main(int argc, char** argv) {
    if (argc != 6) { std::cerr << "am_tap input.f32 output.f32 rate agc offsetHz\n"; return 2; }
    const int rate = std::stoi(argv[3]);
    const bool agc = std::stoi(argv[4]) != 0;
    const int offset = std::stoi(argv[5]);
    std::ifstream in(argv[1], std::ios::binary);
    std::ofstream out(argv[2], std::ios::binary);
    if (!in || !out) return 3;
    std::vector<float> samples;
    float x;
    while (in.read(reinterpret_cast<char*>(&x), sizeof(x))) samples.push_back(x);
    if (samples.size() < 2 || !in.eof()) return 4;
    double peak = 1e-9;
    for (auto v : samples) { if (!std::isfinite(v)) return 5; peak = std::max(peak, std::abs(double(v))); }
    sdr::AmDemodulator am(rate, 10000);
    am.setAgc(agc);
    am.tune(offset);
    std::vector<uint8_t> iq;
    std::vector<float> pcm;
    const uint64_t total = uint64_t(samples.size()) * rate / 12000;
    for (uint64_t first = 0; first < total; first += 16384) {
        const size_t count = std::min<uint64_t>(16384, total - first);
        iq.resize(count * 2);
        for (size_t j = 0; j < count; ++j) {
            const double t = double(first + j) * 12000 / rate;
            const size_t k = size_t(t);
            const double a = samples[k];
            const double b = samples[std::min(k + 1, samples.size() - 1)];
            const double envelope = 0.45 + 0.30 * (a + (b-a) * (t-k)) / peak;
            const double phase = 2 * sdr::PI * offset * double(first+j) / rate;
            iq[2*j] = uint8_t(std::clamp(std::lround(127.5 + 127.5 * envelope * std::cos(phase)), 0L, 255L));
            iq[2*j+1] = uint8_t(std::clamp(std::lround(127.5 + 127.5 * envelope * std::sin(phase)), 0L, 255L));
        }
        am.process(iq.data(), int(iq.size()), pcm);
        out.write(reinterpret_cast<const char*>(pcm.data()), pcm.size()*sizeof(float));
    }
    return out ? 0 : 6;
}
