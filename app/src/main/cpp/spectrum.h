#pragma once
#include <array>
#include <complex>
#include <cstdint>
#include <cmath>
#include <algorithm>
#include <stdexcept>

namespace sdr {
constexpr int FFT_SIZE = 2048;
constexpr int FFT_HOP = FFT_SIZE / 2;
constexpr int SPECTRUM_MAX_COMPLEX = 32768;

// Immutable process-wide plan. Scratch buffers remain invocation/worker-local.
struct SpectrumPlan {
    std::array<double, FFT_SIZE> window{};
    std::array<int, FFT_SIZE> reversed{};
    std::array<std::complex<double>, FFT_SIZE / 2> twiddle{};
    std::array<double, FFT_SIZE> overlapPower{};
    double coherentPower = 0;
    SpectrumPlan() {
        constexpr double pi = 3.14159265358979323846;
        double sum = 0, energy = 0;
        for (int i = 0; i < FFT_SIZE; ++i) {
            window[i] = 0.5 - 0.5 * std::cos(2 * pi * i / (FFT_SIZE - 1));
            sum += window[i]; energy += window[i] * window[i];
            int value = i, reverse = 0;
            for (int bit = FFT_SIZE; bit > 1; bit >>= 1) { reverse = (reverse << 1) | (value & 1); value >>= 1; }
            reversed[i] = reverse;
        }
        coherentPower = sum * sum;
        for (int i = 0; i < FFT_SIZE / 2; ++i) twiddle[i] = std::polar(1.0, -2 * pi * i / FFT_SIZE);
        // Periodogram covariance for overlapping Hann windows under white noise.
        for (int lag = 0; lag < FFT_SIZE; ++lag) {
            double cross = 0;
            for (int i = 0; i + lag < FFT_SIZE; ++i) cross += window[i] * window[i + lag];
            overlapPower[lag] = (cross / energy) * (cross / energy);
        }
    }
};
inline const SpectrumPlan& spectrumPlan() { static const SpectrumPlan plan; return plan; }

template<typename SampleAt>
inline void spectrumWindowPower(SampleAt sampleAt, std::array<std::complex<double>, FFT_SIZE>& a,
                                std::array<double, FFT_SIZE>& sum, const SpectrumPlan& plan, bool removeMean = true) {
    std::complex<double> mean{};
    if (removeMean) {
        for (int i = 0; i < FFT_SIZE; ++i) mean += sampleAt(i);
        mean /= FFT_SIZE;
    }
    for (int i = 0; i < FFT_SIZE; ++i)
        a[plan.reversed[i]] = (sampleAt(i) - mean) * plan.window[i];
    for (int len = 2; len <= FFT_SIZE; len <<= 1) {
        const int stride = FFT_SIZE / len;
        for (int i = 0; i < FFT_SIZE; i += len)
            for (int j = 0; j < len / 2; ++j) {
                const auto u = a[i+j], v = a[i+j+len/2] * plan.twiddle[j*stride];
                a[i+j] = u + v; a[i+j+len/2] = u - v;
            }
    }
    for (int i = 0; i < FFT_SIZE; ++i) sum[i] += std::norm(a[(i+FFT_SIZE/2) % FFT_SIZE]);
}

inline void windowPower(const uint8_t* iq, std::array<std::complex<double>, FFT_SIZE>& a,
                        std::array<double, FFT_SIZE>& sum, const SpectrumPlan& plan) {
    spectrumWindowPower([iq](int i) {
        return std::complex<double>((iq[2*i] - 127.5) / 127.5, (iq[2*i+1] - 127.5) / 127.5);
    }, a, sum, plan);
}

inline void spectrumPowerToDb(const std::array<double, FFT_SIZE>& power, int windows,
                              const SpectrumPlan& plan, float* db) {
    for (int i = 0; i < FFT_SIZE; ++i)
        db[i] = float(10 * std::log10(std::max(1e-14, power[i] / (windows * plan.coherentPower))));
}

// Welch: 2048-bin Hann windows, approximately 50% overlap; irregular final
// sizes distribute starts uniformly so both ends of the selected block are used.
// Average POWER before dB conversion. Bin-centered unit complex tone = 0 dBFS.
// No cross-block history, padding, source mixing or temporal smoothing here.
inline double welchSpectrum(const uint8_t* iq, int count, float* db) {
    if (count < FFT_SIZE || count > SPECTRUM_MAX_COMPLEX) throw std::invalid_argument("spectrum complex count");
    const auto& plan = spectrumPlan();
    const int windows = 1 + (count - FFT_SIZE + FFT_HOP - 1) / FFT_HOP;
    std::array<std::complex<double>, FFT_SIZE> scratch{};
    std::array<double, FFT_SIZE> power{};
    std::array<int, SPECTRUM_MAX_COMPLEX / FFT_HOP> starts{};
    double covariance = windows;
    for (int w = 0; w < windows; ++w) {
        const int start = windows == 1 ? 0 : w * (count - FFT_SIZE) / (windows - 1);
        starts[w] = start;
        for (int previous = 0; previous < w; ++previous) {
            const int lag = start - starts[previous];
            if (lag < FFT_SIZE) covariance += 2 * plan.overlapPower[lag];
        }
        windowPower(iq + 2 * start, scratch, power, plan);
    }
    spectrumPowerToDb(power, windows, plan, db);
    return double(windows) * windows / covariance;
}
// Single-window compatibility for the existing reference tests.
inline void spectrum(const uint8_t* iq, float* db) { welchSpectrum(iq, FFT_SIZE, db); }
}
