// SPDX-License-Identifier: GPL-3.0-or-later
// Compile against both trees for exact comparison, and against an extended registry
// for declaration-only 3/6 MS/s qualification. No backend is enabled by this test.
#include "nfm.h"
#include "consumers/ais_channelizer.h"
#include "consumers/rs41_discriminator.h"
#include "consumers/ism_envelope.h"
#include "acars_channel_bank.h"
#include <cassert>
#include <fstream>
#include <random>
#include <string>
#include <vector>
#include <iostream>
#include <new>
#include <cstdlib>
namespace { bool measure=false; size_t allocations=0; }
__attribute__((noinline)) void* operator new(size_t size) { if(measure) ++allocations; if(auto p=std::malloc(size))return p;throw std::bad_alloc(); }
__attribute__((noinline)) void* operator new[](size_t n){return ::operator new(n);}
__attribute__((noinline)) void operator delete(void* p)noexcept{std::free(p);} __attribute__((noinline)) void operator delete[](void* p)noexcept{std::free(p);}
__attribute__((noinline)) void operator delete(void* p,size_t)noexcept{std::free(p);}__attribute__((noinline)) void operator delete[](void* p,size_t)noexcept{std::free(p);}
template<class T> void save(std::ostream& o,const T& v){o.write(reinterpret_cast<const char*>(&v),sizeof v);}
void dump(std::ostream& out, int rate, const std::vector<std::complex<float>>& input, bool split) {
    sdr::NfmDemodulator nfm(rate,12500,sdr::NfmDemodulator::Rates::Native);
    sdr::ais_detail::Bank ais(rate,162000000);
    sdr::rs41_detail::Discriminator rs(rate);
    sdr::ism_detail::Envelope ism(rate);
    sdr::acars_detail::ChannelBank acars;
    int64_t frequencies[]{131725000};
    acars.reset(rate,131625000,frequencies,1);
    for (int pass=0;pass<2;++pass) {
        allocations=0;measure=true;
        nfm.reset();ais.reset();rs.reset();ism.reset(73001);acars.reset(rate,131625000,frequencies,1);
        measure=false;assert(allocations==0);
        // No construction/reset/steady work allocation. The dump stream itself is unmeasured.
        allocations=0;
        size_t first=0,block=0;uint64_t nfmCount=0,rsOrdinal=1,aisOrdinal=1;
        const size_t widths[]{1,37,4096,16384,4032};
        while(first<input.size()) {
            auto count=std::min(split?widths[block++%5]:size_t(16384),input.size()-first);
            ais.beginBlock();sdr::ism_detail::PulseBatch pulses;float pcm[1024];
            for(size_t n=0;n<count;++n) {
                measure=true;
                float audio=0; bool ready=nfm.push(input[first+n],audio);
                double fm=0;bool demod=rs.push(input[first+n].real(),input[first+n].imag(),fm);
                ais.push(input[first+n].real(),input[first+n].imag(),int(n));
                ism.push(input[first+n].real(),input[first+n].imag(),73001+first+n,int(n),pulses);
                measure=false;
                if(ready){save(out,first+n);save(out,audio);++nfmCount;}
                if(demod){assert(std::isfinite(fm));save(out,first+n);save(out,fm);
#ifdef EXTENDED_REGISTRY
                    ++rsOrdinal;assert(first+n==rsOrdinal*uint64_t(rate)/64000-1);
#endif
                }
            }
            for(const auto& lane:ais.channels){save(out,lane.count);for(int i=0;i<lane.count;++i){save(out,lane.levels[i]);save(out,lane.offsets[i]);}}
#ifdef EXTENDED_REGISTRY
            for(int i=0;i<ais.channels[0].count;++i){++aisOrdinal;assert(first+ais.channels[0].offsets[i]==aisOrdinal*uint64_t(rate)/32000-1);}
#endif
            save(out,pulses.count);for(int i=0;i<pulses.count;++i){save(out,pulses.types[i]);save(out,pulses.highs[i]);save(out,pulses.gaps[i]);save(out,pulses.offsetsComplex[i]);}
            measure=true;auto size=acars.process(0,input.data()+first,uint32_t(count),pcm);measure=false;
            save(out,size);for(uint32_t i=0;i<size;++i){assert(std::isfinite(pcm[i]));save(out,pcm[i]);}
            first+=count;
        }
        assert(allocations==0);
        assert(nfmCount==input.size()*uint64_t(64000)/rate);
        (void)rsOrdinal;(void)aisOrdinal;
    }
}
int main(int argc,char** argv) {
    assert(argc==2);std::ofstream out(argv[1],std::ios::binary);
    std::mt19937 random(8080);std::vector<std::complex<float>> input(131101);
    for(auto& x:input)x={float(int(random()%65536)-32768)/32768,float(int(random()%65536)-32768)/32768};
#ifdef EXTENDED_REGISTRY
    for(int rate:{3000000,6000000}) {
        assert(sdr::input_rates::accepts(rate));assert(sdr::ais_detail::acceptsPool(rate,162000000));
        assert(sdr::rs41_detail::acceptsPool(rate,403000000));assert(sdr::ism_detail::acceptsPool(rate,433920000));
        assert(!sdr::input_rates::integerDecimable(rate,256000));
        dump(out,rate,input,false);dump(out,rate,input,true);
    }
#else
    for(int rate:{1024000,2000000,2048000,5120000}) {dump(out,rate,input,false);dump(out,rate,input,true);}
#endif
    assert(out.good());std::cout<<"PASS rate paths, original-sample positions, resets, splits, bounded/no-allocation processing\n";
}
