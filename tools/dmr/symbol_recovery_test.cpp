// SPDX-License-Identifier: GPL-3.0-or-later
// Regression: a BS-trained sampler must not contaminate MS/direct transitions.
#include "dmr_engine.h"
#include <cassert>
#include <cstdio>
#include <vector>
#ifdef NDEBUG
#error Assertions required
#endif
int main(int argc,char** argv) {
    assert(argc==4);zare::DmrEngine engine;uint64_t next=0;
    const int files[]={1,2,1,3,1,2}, kinds[]={0,1,0,2,0,1};
    for(int part=0;part<6;++part) {
        const uint64_t boundary=next;
        FILE* in=fopen(argv[files[part]],"rb");assert(in);
        std::vector<int16_t> samples(97);size_t n;unsigned frames=0;
        while((n=fread(samples.data(),2,samples.size(),in))) {
            engine.push(samples.data(),n,next);next+=n;
            for(const auto& f:engine.drain()) {
                // Real filter lookahead can finish the previous burst during the
                // first35 input samples of the next preamble. It is still old
                // traffic until a new sync establishes the form; no fake padding.
                if(part && f.inputKind==kinds[part-1] && f.inputSample<boundary+64) {
                    assert(f.pcmIndex==431*160);continue;
                }
                if(f.inputSample>=next || f.inputKind!=kinds[part])fprintf(stderr,"part=%d kind=%d expected=%d observation=%llu next=%llu\n",part,f.inputKind,kinds[part],(unsigned long long)f.inputSample,(unsigned long long)next);
                assert(f.inputSample<next && f.inputKind==kinds[part]);
                assert(f.color==4 && f.privacy==0 && !f.privacyOverride);
                if(kinds[part]==0 && f.slot==1)assert(f.source==123001 && f.target==91);
                else assert(f.source==234002 && f.target==92);
                assert(f.slotKnown==(kinds[part]!=1));++frames;
            }
        }
        fclose(in);fprintf(stderr,"part=%d kind=%d frames=%u\n",part,kinds[part],frames);assert(frames>=400);
    }
    engine.finish();assert(engine.drain().empty());
    assert(engine.stats().audioDrops==0);
    puts("BS -> MS -> BS -> direct -> BS -> MS on one source clock passed");
}
