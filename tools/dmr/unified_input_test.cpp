// SPDX-License-Identifier: GPL-3.0-or-later
#include "dmr_iq_frontend.h"
#include "pool/iq_convert.h"
#include <cassert>
#include <cmath>
#include <iostream>
#include <vector>
using namespace zare;
namespace {
constexpr double Pi=3.14159265358979323846;
constexpr uint64_t Origin=(1ULL<<43)+19;
struct Result {std::vector<int16_t> pcm;std::vector<DmrIqPosition> clocks;};
Result run(int rate,int offset,int encoding,size_t chunk,double amplitude=0.7) {
    DmrIqFrontend f({"source","epoch",rate,433000000,433000000+offset,{}});f.reset(Origin);
    std::array<uint8_t,65537> bytes{}; // +1 deliberately unaligns the CS16 input
    std::array<sdr::cf32,16384> iq{};Result out;
    size_t total=rate/25;
    for(size_t first=0;first<total;) {
        size_t n=std::min(chunk,total-first);
        for(size_t i=0;i<n;++i) {
            double t=(first+i)/double(rate),p=2*Pi*offset*t+5*std::sin(2*Pi*300*t);
            float a=amplitude*std::cos(p),b=amplitude*std::sin(p);
            if(encoding<2) {
                bytes[2*i]=uint8_t(std::lround(127.5+100*std::cos(p)));
                bytes[2*i+1]=uint8_t(std::lround(127.5+100*std::sin(p)));
            } else if(encoding<4) {
                int16_t v[2]={int16_t(std::lround(32768*a)),int16_t(std::lround(32768*b))};
                for(int c=0;c<2;++c) {bytes[1+4*i+2*c]=uint16_t(v[c])&255;bytes[2+4*i+2*c]=uint16_t(v[c])>>8;}
            } else iq[i]={a,b};
        }
        DmrDiscriminatorBlock block;
        if(encoding==0)block=f.process(bytes.data(),2*n,Origin+first);
        else {
            if(encoding==1)assert(sdr::convertCu8(bytes.data(),2*n,n,iq.data(),iq.size()).valid);
            else if(encoding==2)assert(sdr::convertCs16(bytes.data()+1,4*n,n,iq.data(),iq.size()).valid);
            else if(encoding==3)for(size_t i=0;i<n;++i)
                iq[i]={sdr::iq_input::cs16(sdr::iq_input::signedLe(bytes.data()+1+4*i)),
                       sdr::iq_input::cs16(sdr::iq_input::signedLe(bytes.data()+3+4*i))};
            block=f.processCf32(iq.data(),n,Origin+first);
        }
        for(size_t i=0;i<block.count;++i) {out.pcm.push_back(block.pcm[i]);out.clocks.push_back(f.position(block.first+i));}
        first+=n;
    }
    return out;
}
// A center-channel FM tone alternates deviation every 10 ms. Each segment
// contains whole turns, so the imposed complex offset is independently known.
Result dcFixture(DmrIqFrontend& frontend, int rate, int offset, size_t chunk,
                 std::complex<float> bias) {
    Result result;
    frontend.reset(Origin);
    std::array<std::complex<float>, 16384> iq;
    size_t duration = rate / 10;
    for (size_t first = 0; first < duration;) {
        size_t n = std::min(chunk, duration - first);
        for (size_t j = 0; j < n; ++j) {
            size_t sample = first + j;
            int deviation = (sample / (rate / 100)) % 2 == 0 ? 1000 : -2000;
            double phase = 2 * Pi * (offset + deviation) * sample / rate;
            iq[j] = bias + std::complex<float>(0.01 * std::cos(phase), 0.01 * std::sin(phase));
        }
        const auto block = frontend.processCf32(iq.data(), n, Origin + first);
        for (size_t j = 0; j < block.count; ++j) {
            result.pcm.push_back(block.pcm[j]);
            result.clocks.push_back(frontend.position(block.first + j));
        }
        first += n;
    }
    return result;
}
void equal(const Result& a,const Result& b) {assert(a.pcm==b.pcm && a.clocks==b.clocks && a.pcm.size()>1000);}
}
int main() {
    // Exhaustive signed codes, including endpoints and sub-CU8 precision.
    for(int code=-32768;code<=32767;++code) {
        uint8_t b[2]={uint8_t(code&255),uint8_t((uint16_t(code)>>8)&255)};
        assert(sdr::iq_input::signedLe(b)==code);
        assert(sdr::iq_input::cs16(code)==code/32768.0f);
    }
    unsigned cases=0;
    for(int rate:{1024000,2048000,2000000,5120000})for(int offset:{-100000,0,100000}) {
        auto raw=run(rate,offset,0,16384),cs=run(rate,offset,2,16384);
        for(size_t chunk:{size_t(1),size_t(37),size_t(4096),size_t(16384)}) {
            equal(raw,run(rate,offset,1,chunk));
            equal(cs,run(rate,offset,3,chunk));cases+=2;
        }
        // CF32 retains signal amplitudes below one CS16 code. Above the explicit
        // discriminator floor, amplitude must not choose a different DSP path.
        auto hi=run(rate,offset,4,997,0.5),lo=run(rate,offset,4,997,1.0/131072);
        // Startup crosses the frontend's documented low-power floor at
        // different times; compare settled signal after the FIR transients.
        assert(hi.clocks==lo.clocks);
        assert(std::equal(hi.pcm.begin()+400,hi.pcm.end(),lo.pcm.begin()+400));++cases;
    }
    for (int rate : {1024000, 2048000, 2000000, 5120000}) {
        for (int offset : {0, 3000}) {
            DmrIqFrontend frontend({"source", "epoch", rate, 433000000, 433000000 + offset, {}});
            auto clean = dcFixture(frontend, rate, offset, 997, {});
            auto corrected = dcFixture(frontend, rate, offset, 16384, {0.02f, 0.07f});
            assert(clean.clocks == corrected.clocks);
            // Allow 20 ms for detection plus the existing FIR startup.
            for (size_t j = 1440; j < clean.pcm.size(); ++j)
                assert(std::abs(clean.pcm[j] - corrected.pcm[j]) <= 1);
            equal(corrected, dcFixture(frontend, rate, offset, 37, {0.02f, 0.07f}));
            // Reset on a gap/retune must discard the previous bias immediately.
            equal(clean, dcFixture(frontend, rate, offset, 4096, {}));
        }
    }
    std::cout << "DC rejection PASS: 4 rates, center and +3 kHz, fragmented blocks and fresh epochs\n";
    std::cout<<"unified input PASS cases="<<cases<<" signedCodes=65536: CU8/Float and unaligned CS16/Float exact PCM+fractional clocks; fragments 1/37/4096/16384; sub-CS16 CF32 precision\n";
}
