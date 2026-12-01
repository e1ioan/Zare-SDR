// Test-only frozen 0.36.7 FFT; original Zare code, project GPL-3.0-or-later.
#pragma once
#include <array>
#include <complex>
#include <cstdint>
#include <cmath>
#include <algorithm>

namespace reference0367 {
constexpr int FFT_SIZE = 2048;
// Hann-windowed complex FFT, DC mean removed, FFT-shifted, coherent-gain
// normalization: a unit-magnitude bin-centered complex sinusoid is 0 dBFS.
inline void spectrum(const uint8_t* iq, float* db) {
    constexpr double pi = 3.14159265358979323846;
    std::array<std::complex<double>, FFT_SIZE> a{};
    std::complex<double> mean{};
    for (int i=0; i<FFT_SIZE; ++i) mean += std::complex<double>((iq[2*i]-127.5)/127.5, (iq[2*i+1]-127.5)/127.5);
    mean /= FFT_SIZE;
    double sumWindow=0;
    for (int i=0; i<FFT_SIZE; ++i) {
        double w=0.5-0.5*std::cos(2*pi*i/(FFT_SIZE-1)); sumWindow+=w;
        a[i]=(std::complex<double>((iq[2*i]-127.5)/127.5, (iq[2*i+1]-127.5)/127.5)-mean)*w;
    }
    for (int i=1,j=0; i<FFT_SIZE; ++i) {
        int bit=FFT_SIZE>>1;
        for (;j&bit;bit>>=1) j^=bit;
        j^=bit; if(i<j) std::swap(a[i],a[j]);
    }
    for(int len=2;len<=FFT_SIZE;len<<=1) {
        auto root=std::polar(1.0,-2*pi/len);
        for(int i=0;i<FFT_SIZE;i+=len) {
            std::complex<double> w(1,0);
            for(int j=0;j<len/2;++j) { auto u=a[i+j],v=a[i+j+len/2]*w; a[i+j]=u+v; a[i+j+len/2]=u-v; w*=root; }
        }
    }
    for(int i=0;i<FFT_SIZE;++i) db[i]=float(10*std::log10(std::max(1e-14,std::norm(a[(i+FFT_SIZE/2)%FFT_SIZE])/(sumWindow*sumWindow))));
}
}
