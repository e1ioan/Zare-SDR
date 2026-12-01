// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once
#include <array>
#include <cmath>
#include <cstdint>

namespace sdr::adsb_detail {
// Six-lobe Lanczos interpolation. Both supported clocks and the 1/8-sample
// phase bank land on this 1/1000 grid. Plans are built once, outside scanning.
class Interpolation {
    std::array<std::array<double,12>,1000> weights_{};
public:
    Interpolation() {
        constexpr double pi = 3.14159265358979323846;
        auto sinc = [=](double x) { return std::abs(x)<1e-12 ? 1.0 : std::sin(pi*x)/(pi*x); };
        for (int phase=0;phase<1000;++phase) {
            double sum=0;
            for (int tap=0;tap<12;++tap) {
                const double x=phase/1000.0-(tap-5);
                const double w=std::abs(x)<6 ? sinc(x)*sinc(x/6) : 0;
                weights_[phase][tap]=w;sum+=w;
            }
            for(auto& w:weights_[phase])w/=sum;
        }
    }
    template<class Read> double sample(int64_t index,double fraction,Read read) const {
        int phase=static_cast<int>(std::lround(fraction*1000));
        if(phase==1000){phase=0;++index;}
        double value=0;
        for(int tap=0;tap<12;++tap)value+=weights_[phase][tap]*read(index+tap-5);
        return value;
    }
};
} // namespace sdr::adsb_detail
