// SPDX-License-Identifier: GPL-3.0-or-later
#include "dmr_engine.h"
#include "dmr_iq.h"
#include <optional>
#include <string>
#include "doublebuffer.h"
#include <cassert>
#include <cstdio>
#include <vector>
#include <stdexcept>
#ifdef NDEBUG
#error Assertions required
#endif
int main(int argc,char**argv) {
    if(argc==5 && std::string(argv[1])=="--iq") {
        zare::DmrIqEngine e;e.start({"replay","original",1024000,433000000,433100000,{}},123456,1);
        uint64_t next=123456;std::optional<zare::DmrIqAudio> held;
        for(int mode=0;mode<3;++mode) {
            FILE* f=fopen(argv[mode+2],"rb");assert(f);std::vector<uint8_t> iq(32768);size_t n;int frames=0;std::optional<zare::DmrIqAudio> last;
            while((n=fread(iq.data(),1,iq.size(),f))) {
                assert(e.push(iq.data(),n,next,1));next+=n/2;
                for(const auto& a:e.drain(1)) {
                    assert(e.current(a) && a.observedPosition.sample<next);
                    assert(a.voice.inputKind==(mode?2:1) && a.voice.slot==(mode==2?2:1));
                    assert(a.voice.inputGeneration==(uint64_t)mode);
                    if(held && mode)assert(!e.current(*held));last=a;++frames;
                }
            }
            fclose(f);assert(frames>=400);assert(e.voiceInputRevision()==(uint64_t)mode);
            assert(last);held=last;
        }
        assert(e.stats().gaps==0 && e.stats().outputDrops==0);
        e.finish(1);e.cancel();assert(e.drain(1).empty());
        puts("IQ forms switched on one continuous original clock; stale-form/current/EOF/cancel checks passed");return 0;
    }
    assert(argc==4);zare::DmrEngine engine;uint64_t next=0,revision=0;
    // Both mirrored halves must update correctly when the bounded ring wraps.
    DSDcc::DoubleBuffer<int> ring(8);
    for(int n=0;n<40;++n) {ring.push(n);ring.setBack(3,99);assert(ring.getBack(4)[1]==99);}
    for(int mode=0;mode<3;++mode) {
        FILE* file=fopen(argv[mode+1],"rb");assert(file);
        std::vector<int16_t> p(240);size_t n;uint64_t frames=0;
        while((n=fread(p.data(),2,p.size(),file))) {
            engine.push(p.data(),n,next);next+=n;
            for(const auto& f:engine.drain()) {
                assert(f.inputKind==(mode?2:1));assert(f.slot==(mode==2?2:1));
                assert(f.slotKnown==(mode!=0));assert(f.inputSample<next);
                assert(f.inputGeneration==(uint64_t)mode);
                assert(f.source==234002 && f.target==92 && f.color==4);++frames;
            }
        }
        fclose(file);assert(frames>=400);assert(engine.inputRevision()==(uint64_t)mode);
        revision=engine.inputRevision();
    }
    engine.finish();engine.finish();assert(engine.drain().empty());
    bool threw=false;int16_t zero=0;
    try {engine.push(&zero,1,next);}catch(const std::logic_error&){threw=true;}
    assert(threw);engine.reset(12345);assert(engine.inputRevision()==0 && engine.drain().empty());
    engine.push(&zero,1,12345);
    printf("MS -> direct1 -> direct2: revision=%llu; source clock preserved, old-mode output flushed, terminal EOF/reset and mirrored history checks passed\n",(unsigned long long)revision);
}
