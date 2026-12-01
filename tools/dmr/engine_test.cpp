// SPDX-License-Identifier: GPL-3.0-or-later
#include "dmr_engine.h"
#include "fec.h"
#include <cassert>
#include <cstdio>
#include <vector>
#include <stdexcept>
#ifdef NDEBUG
#error "DMR regression assertions must remain enabled"
#endif
int main(int argc,char**argv) {
    // Regression: every one-bit location in every row corrects THAT row.
    DSDcc::Hamming_16_11_4 fec;
    for(int row=0;row<7;++row)for(int bit=0;bit<16;++bit) {
        unsigned char matrix[112]={};matrix[row*16+bit]=1;
        assert(fec.decode(matrix,nullptr,7));
        for(auto b:matrix)assert(b==0);
    }
    zare::DmrEngine e;std::vector<int16_t> quiet(16384);
    e.push(quiet.data(),quiet.size(),0);assert(e.drain().empty());
    auto old=e.revision();e.push(quiet.data(),200,50000);assert(e.revision()>old);
    assert(e.drain().empty());
    try {e.push(quiet.data(),16385,50200);assert(false);}catch(const std::invalid_argument&){}
    const auto samplesBeforeEof=e.stats().samples;
    e.finish();assert(e.finished() && e.drain().empty());
    const auto suppressedAtEof=e.stats().suppressed;
    e.finish();assert(e.stats().suppressed==suppressedAtEof);
    for(auto first: {uint64_t(50200),uint64_t(90000)}) {
        try {e.push(quiet.data(),1,first);assert(false);}catch(const std::logic_error&){}
    }
    assert(e.stats().samples==samplesBeforeEof);
    e.reset(123);assert(!e.finished());e.push(quiet.data(),1,123);
    if(argc==2) {
        FILE* f=fopen(argv[1],"rb");assert(f);size_t count;uint64_t first=0;
        e.reset();
        const auto priorSamples=e.stats().samples;
        while((count=fread(quiet.data(),2,quiet.size(),f))) {e.push(quiet.data(),count,first);first+=count;}
        e.finish();assert(e.finished());
        const auto atEof=e.stats();e.finish();
        assert(e.stats().suppressed==atEof.suppressed && e.stats().samples==priorSamples+first);
        auto out=e.drain();assert(!out.empty() && out.size()<=48);assert(e.stats().audioDrops>0);
        uint64_t previousCall=0, previousPcm=0;
        for(auto& a:out) {
            assert(a.slot==2 && a.source==2222223 && a.target==19535 && a.color==4);
            assert(a.revision==e.revision());
            assert(a.inputSample<first && a.pcmIndex%160==0);
            if(a.call==previousCall)assert(a.pcmIndex>=previousPcm+160);
            previousCall=a.call;previousPcm=a.pcmIndex;
        }
        old=e.revision();e.reset(first+1000);assert(e.revision()>old && e.drain().empty());
        fclose(f);
    }
    puts("112 Hamming row regressions; silence, bounds, gaps, terminal/idempotent EOF, codec indices, queue cap and stale-output reset passed");
}
