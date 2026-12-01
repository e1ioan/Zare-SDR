#include "../app/src/main/cpp/spectrum.h"
#include <cassert>
#include <iostream>
int main() {
    std::array<uint8_t,2*sdr::FFT_SIZE> iq{};
    std::array<float,sdr::FFT_SIZE> db{};
    for(int sign: {-1,1}) {
        for(int i=0;i<sdr::FFT_SIZE;++i) {
            double a=sign*2*3.14159265358979323846*256*i/sdr::FFT_SIZE;
            iq[2*i]=uint8_t(std::round(127.5+80*std::cos(a)));
            iq[2*i+1]=uint8_t(std::round(127.5+80*std::sin(a)));
        }
        sdr::spectrum(iq.data(),db.data());
        auto peak=std::max_element(db.begin(),db.end())-db.begin();
        assert(peak==1024+sign*256);
        assert(std::abs(db[peak]-20*std::log10(80.0/127.5))<0.15);
        for(float v:db) assert(std::isfinite(v));
    }
    iq.fill(128); sdr::spectrum(iq.data(),db.data());
    for(float v:db) assert(v<=-139.9f);
    std::cout<<"PASS: positive/negative tone bins, amplitude normalization, DC removal, finite output\n";
}
