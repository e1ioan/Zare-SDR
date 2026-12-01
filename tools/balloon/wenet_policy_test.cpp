// SPDX-License-Identifier: GPL-3.0-or-later
#include "../../native/wenet/wenet_modem.h"
#include <cassert>
#include <cstdlib>
#include <fstream>
#include <iostream>
#include <new>
static bool processing=false;
extern "C" {
void* __real_malloc(size_t);
void* __real_calloc(size_t,size_t);
void* __real_realloc(void*,size_t);
void* __wrap_malloc(size_t n) {assert(!processing);return __real_malloc(n);}
void* __wrap_calloc(size_t n,size_t s) {assert(!processing);return __real_calloc(n,s);}
void* __wrap_realloc(void* p,size_t n) {assert(!processing);return __real_realloc(p,n);}
}
void* operator new(size_t n) {assert(!processing);if(auto p=__real_malloc(n))return p;throw std::bad_alloc();}
void* operator new[](size_t n) {return ::operator new(n);}
void operator delete(void* p) noexcept {std::free(p);}
void operator delete[](void* p) noexcept {std::free(p);}
void operator delete(void* p,size_t) noexcept {std::free(p);}
void operator delete[](void* p,size_t) noexcept {std::free(p);}
using namespace sdr::balloon;
int main(int argc,char**argv) {
    assert(argc==2);
    for(auto profile:{WenetProfile::Classic,WenetProfile::V2})for(uint32_t rate:{2000000,2048000,3000000}) {
        WenetModem modem({profile,rate,0,double(rate)});
        std::array<std::complex<float>,4096> zeros{};
        processing=true;
        modem.push(zeros.data(),zeros.size(),0);modem.gap(10000);
        modem.push(zeros.data(),zeros.size(),10000);
        modem.finish();modem.finish();modem.cancel();processing=false;
        assert(modem.stats().packets==0);
        bool rejected=false;
        try {WenetModem narrow({profile,rate,0,250000});}catch(const std::invalid_argument&){rejected=true;}
        assert(rejected);
        sdr::rate_conversion::Converter<std::complex<float>> converter({rate,WenetModem::rate(profile),127,WenetModem::passband(profile)});
        size_t outputs=0;
        for(size_t n=0;n<10000;n++){std::complex<float> y;if(converter.push({0,0},y))++outputs;}
        assert(outputs==uint64_t(10000)*WenetModem::rate(profile)/rate);
        // Independent single-tone response, without any modem/framing.
        auto gain=[&](double hz) {
            converter.reset();double total=0;size_t count=0;
            for(size_t n=0;n<10000;n++) {
                const double a=2*3.14159265358979323846*hz*n/rate;
                std::complex<float> y;
                if(converter.push({float(std::cos(a)),float(std::sin(a))},y) && n>1000) {total+=std::norm(y);++count;}
            }
            return total/count;
        };
        assert(gain(50000)>.98 && gain(650000)<.0001);
    }
    std::ifstream in(argv[1],std::ios::binary);std::vector<float> symbols;float soft;
    while(in.read(reinterpret_cast<char*>(&soft),4))symbols.push_back(soft);
    WenetFramer framer(WenetProfile::V2);WenetStats stats;WenetPacket packet;
    processing=true;
    for(float value:symbols)framer.push(value,packet,stats);
    framer.reset();processing=false;
    assert(stats.packets==24 && stats.correctedBits>0);
    std::cout<<"PASS conversion ratios/passband/stopband, 3 MS/s extension, bandwidth refusal, zero input, no heap allocation in push/gap/FEC\n";
}
