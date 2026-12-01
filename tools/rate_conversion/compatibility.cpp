// SPDX-License-Identifier: GPL-3.0-or-later
// Compare exact .72 numerical streams. The same harness is compiled with each tree's headers.
#include "am_coarse.h"
#include "consumers/ais_channelizer.h"
#include "consumers/rs41_discriminator.h"
#include "consumers/ism_envelope.h"
#include "dmr_iq_frontend.h"
#include <fstream>
#include <iostream>
#include <random>

template<class T> void save(std::ostream& out, const T& value) {
    out.write(reinterpret_cast<const char*>(&value), sizeof(value));
}

int main(int argc, char** argv) {
    if (argc != 2) return 2;
    std::ofstream out(argv[1], std::ios::binary);
    std::mt19937 random(7272);
    std::vector<std::complex<float>> input(65536);
    for (size_t n = 0; n < input.size(); ++n) {
        const float r = float(int(random() % 65536) - 32768) / 32768;
        const float i = float(int(random() % 65536) - 32768) / 32768;
        input[n] = n % 11 ? std::complex<float>{r, i} : std::complex<float>{1e-9f, -2e-9f};
    }
    for (int rate : {1024000, 2048000, 2000000, 5120000}) {
        std::cerr << rate << " AM " << out.tellp() << "\n";
        sdr::AmCoarse am(rate);
        for (int reset = 0; reset < 2; ++reset) {
            am.reset();
            for (size_t n = 0; n < input.size(); ++n) {
                std::complex<float> value;
                if (am.push(input[n], value)) { save(out, n); save(out, value); }
            }
        }
        std::cerr << rate << " ASR " << out.tellp() << "\n";
        if (rate != 5120000) {
            sdr::ais_detail::Bank ais(rate, 162000000);
            sdr::rs41_detail::Discriminator rs(rate);
            sdr::ism_detail::Envelope ism(rate);
            for (int reset = 0; reset < 2; ++reset) {
                ais.reset(); rs.reset(); ism.reset(73001);
                size_t first = 0, block = 0;
                while (first < input.size()) {
                    const size_t widths[]{1,37,4096,16384};
                    const auto count = std::min(widths[block++ % 4], input.size() - first);
                    ais.beginBlock();
                    sdr::ism_detail::PulseBatch pulses;
                    for (size_t n = 0; n < count; ++n) {
                        const auto value = input[first + n];
                        ais.push(value.real(), value.imag(), int(n));
                        double fm;
                        if (rs.push(value.real(), value.imag(), fm)) { save(out, first); save(out, n); save(out, fm); }
                        ism.push(value.real(), value.imag(), 73001 + first + n, int(n), pulses);
                    }
                    for (const auto& channel : ais.channels) {
                        save(out, channel.count);
                        for (int n = 0; n < channel.count; ++n) { save(out, channel.levels[n]); save(out, channel.offsets[n]); }
                    }
                    save(out, pulses.count);
                    for (int n = 0; n < pulses.count; ++n) {
                        save(out, pulses.types[n]); save(out, pulses.highs[n]);
                        save(out, pulses.gaps[n]); save(out, pulses.offsetsComplex[n]);
                    }
                    first += count;
                }
            }
        }
        std::cerr << rate << " DMR " << out.tellp() << "\n";
        zare::DmrIqSource source{"float", "segment", rate, 433000000, 433100000, {}};
        zare::DmrIqFrontend dmr(source);
        for (int reset = 0; reset < 2; ++reset) {
            const uint64_t origin = (1ULL << 40) + 17 + reset * 123;
            dmr.reset(origin);
            size_t at = 0;
            while (at < input.size()) {
                const size_t count = std::min<size_t>(4096, input.size() - at);
                const auto b = dmr.processCf32(input.data() + at, count, origin + at);
                save(out, b.first); save(out, b.count);
                for (size_t n = 0; n < b.count; ++n) {
                    save(out, b.pcm[n]);
                    const auto p = dmr.position(b.first + n);
                    save(out, p.sample); save(out, p.third);
                }
                at += count;
            }
        }
    }
    return out.good() ? 0 : 3;
}
