// SPDX-License-Identifier: GPL-3.0-or-later
#include "../../app/src/main/cpp/consumers/ais_channelizer.h"
#include "../../app/src/main/cpp/consumers/rs41_discriminator.h"

#include <cassert>
#include <cstdio>

namespace {
constexpr int rate = 2000000;

void checkTone(int hz) {
    sdr::RationalChannel2MHz rational;
    sdr::ais_detail::Fir ais(65, 48000, 256000, 2);
    sdr::rs41_detail::Fir rs41(129, 12000, 256000, 4);
    double minimum = 1, maximum = 0, aisPeak = 0, rs41Peak = 0;
    int ordinal = 0;
    for (int n = 0; n < 32768; ++n) {
        const double angle = 2 * sdr::ais_detail::pi * hz * n / rate;
        std::complex<float> out;
        if (!rational.push({float(std::cos(angle)), float(std::sin(angle))}, out)) continue;
        const int expected = (++ordinal * 125) / 16 - 1;
        assert(n == expected);
        if (n > 4096) {
            minimum = std::min(minimum, double(std::abs(out)));
            maximum = std::max(maximum, double(std::abs(out)));
            if (hz <= 90000) {
                const double tick = ordinal * 125.0 / 16 - 1;
                const auto expectedPhase = std::polar(1.0, 2 * sdr::ais_detail::pi * hz * (tick - 188) / rate);
                const auto measuredPhase = std::complex<double>(out) / double(std::abs(out));
                assert(std::abs(measuredPhase - expectedPhase) < .002);
            }
        }
        if (ais.push(out.real(), out.imag()) && n > 4096)
            aisPeak = std::max(aisPeak, std::hypot(ais.real, ais.imag));
        sdr::rs41_detail::ComplexPair rs;
        if (rs41.push(out.real(), out.imag(), rs) && n > 4096)
            rs41Peak = std::max(rs41Peak, std::hypot(rs[0], rs[1]));
    }
    const auto db = [](double amplitude) { return 20 * std::log10(amplitude); };
    std::printf("%6d Hz rational min=%6.2f dB max=%6.2f dB AIS coarse=%6.2f dB RS41 FIR=%6.2f dB\n",
                hz, db(minimum), db(maximum), db(aisPeak), db(rs41Peak));
    if (hz <= 90000) assert(db(minimum) > -0.2);
    if (hz <= 35000) assert(db(aisPeak) > -0.2);
    if (hz <= 47000) assert(db(aisPeak) > -5.0);
    if (hz <= 8000) assert(db(rs41Peak) > -0.1);
    if (hz >= 128000) assert(db(maximum) < -65.0);
}
}  // namespace

int main() {
    for (int hz : {0, 8000, 12000, 25000, 35000, 47000, 60000, 90000, 100000, 128000, 150000})
        checkTone(hz);
    std::puts("PASS rational emission schedule, fractional phase and measured frontend passbands");
}
