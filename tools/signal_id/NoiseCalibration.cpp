// SPDX-License-Identifier: GPL-3.0-or-later
// Independent white-noise measurement of the production shared conversion plans.
#include "../../app/src/main/cpp/signal_id/noise_calibration.h"
#include <complex>
#include <cstdio>
#include <random>

using namespace sdr;
using namespace sdr::signal_id;
using CF = std::complex<float>;

int main() {
  constexpr unsigned rates[]{
#define SDR_INPUT_RATE(hz, raw, pooled) hz,
#include "../../native/common/input_rates.def"
#undef SDR_INPUT_RATE
  };
  constexpr unsigned widths[]{2500, 6000, 11999, 12000, 15000, 25000, 35000, 40000};
  double worst = 0.;
  unsigned checks = 0;
  for (auto rate : rates) {
    const unsigned stride = input_rates::fskStride(rate);
    rate_conversion::BoxcarCascade<std::complex<double>, 2, 32> coarse;
    coarse.reset(stride);
    rate_conversion::Converter<CF> base(analysisBase(rate, stride));
    std::mt19937 random(rate);
    std::normal_distribution<double> normal;
    std::vector<CF> broad;
    constexpr unsigned samples = 65536;
    broad.reserve(samples);
    unsigned source = 0;
    while (broad.size() < samples) {
      std::complex<double> down;
      CF b;
      const std::complex<double> input(normal(random), normal(random));
      if (coarse.push(input, down, (++source & 4095) == 0) &&
          base.push(CF(down), b))
        broad.push_back(b);
    }
    for (auto width : widths) {
      rate_conversion::Converter<CF> narrow(analysisNarrow(width));
      const auto cal = calibrateNoise(base.plan(), narrow.plan(), stride);
      const unsigned lag = narrow.plan().specification().length / 2;
      double selected = 0., residual = 0.;
      for (unsigned i = 0; i < broad.size(); ++i) {
        CF n;
        narrow.push(broad[i], n);
        if (i < 512) continue;
        selected += std::norm(n);
        residual += std::norm(broad[i - lag] - n);
      }
      const double error = 10 * std::log10(cal.scale * residual / selected);
      worst = std::max(worst, std::abs(error));
      std::printf("%u Hz / %u Hz: scale %.4f, residual ENBW %.1f Hz, error %+.3f dB\n",
                  rate, width, cal.scale, cal.guardHz, error);
      if (!std::isfinite(error) || std::abs(error) > .75 ||
          (width == 40000 && cal.guardHz >= 3000) ||
          (width <= 35000 && cal.guardHz < 3000))
        return 1;
      ++checks;
    }
  }
  std::printf("PASS %u noise calibration cases; worst absolute error %.3f dB\n", checks, worst);
}
