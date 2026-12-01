// SPDX-License-Identifier: GPL-3.0-or-later
#include "probe.h"
#include "iq_pool.h"
#include "core/dsp/Packet.h"
#include <cassert>
#include <cmath>
#include <condition_variable>
#include <iostream>
#include <vector>
#include <future>
#include <functional>
#include <random>
#include <set>
using namespace zare::rsp;
namespace {
std::array<uint8_t,1024> packet(uint32_t index, int seed = 0) {
    std::array<uint8_t,1024> p{};
    for(int b=0;b<4;++b) p[b]=uint8_t(index>>(b*8));
    for (int n=0;n<504;++n) {
        uint16_t v = uint16_t((seed+n*997)%16384);
        p[16+n*2]=uint8_t(v); p[17+n*2]=uint8_t(v>>8);
    }
    return p;
}
std::vector<uint8_t> sequence(int packets, uint32_t first = 0, int leading = 0) {
    std::vector<uint8_t> bytes(size_t(leading), 0x7b);
    for (int i=0;i<packets;++i) { auto p=packet(first+uint32_t(i)*252,i); bytes.insert(bytes.end(),p.begin(),p.end()); }
    return bytes;
}
template<class F> void rejects(F f) { bool bad=false;try { f(); }catch(const std::exception&){bad=true;}assert(bad); }
void splitAndPrecision() {
    for (int leading : {0,512}) for (int chunk : {1,3,511,512,513,1023,1024,1025,32768}) {
        auto p=std::make_unique<PacketStream>(); auto bytes=sequence(71,0xfffffe00u,leading);
        for(size_t at=0;at<bytes.size();at+=size_t(chunk)) p->feed(bytes.data()+at,std::min(size_t(chunk),bytes.size()-at));
        Block b; uint64_t next=0;int packets=0;
        while(p->read(b)) {
            assert(b.first==next);assert(b.count<=4032);assert(b.count%252==0);
            for(size_t k=0;k<b.count*2;++k) {
                const int pn=int((next*2+k)/504), n=int((next*2+k)%504);
                int raw=(pn+n*997)%16384; int expected=(raw>=8192?raw-16384:raw)*4;
                uint16_t word=uint16_t(b.bytes[k*2])|uint16_t(b.bytes[k*2+1])<<8;
                int signedWord=word>=32768?int(word)-65536:word;
                assert(signedWord==expected);
            }
            next+=b.count;packets+=int(b.count/252);
        }
        assert(packets==71);assert(p->stats().counterGapSamples==0);assert(p->stats().alignmentBytes==uint64_t(leading));
    }
    // Independent upstream unpacker comparison, explicitly including signed extrema.
    auto p=packet(0);uint16_t values[]={0,1,8191,8192,16383,4096};
    for(size_t i=0;i<504;++i){auto v=values[i%6];p[16+i*2]=uint8_t(v);p[17+i*2]=uint8_t(v>>8);}
    int16_t i[252],q[252];sdrplay::dsp::unpackScalar(sdrplay::dsp::PacketFormat::Iq14x252,p.data(),i,q);
    assert(i[0]==0&&q[0]==4&&i[1]==32764&&q[1]==-32768&&i[2]==-4&&q[2]==16384);
}
void gapsAndBounds() {
    auto p=std::make_unique<PacketStream>((1ull<<32)+100);auto b=sequence(5);p->feed(b.data(),b.size());
    auto gap=packet(7*252);p->feed(gap.data(),gap.size());Block out;uint64_t count=0;bool saw=false;
    while(p->read(out)){count+=out.count;if(out.flags&CounterGap){saw=true;assert(out.first==(1ull<<32)+100+7*252);}}
    assert(saw&&count==6*252&&p->stats().counterGapSamples==2*252);
    auto reset=packet(0);p->feed(reset.data(),reset.size());assert(p->read(out));assert(out.flags&UnknownGap);
    p->restart(true);b=sequence(600);p->feed(b.data(),b.size());assert(p->stats().highWater==512);
    assert(p->stats().droppedSamples==88*252);assert(p->stats().overflowEvents==88);
    while(p->read(out)){};
    auto after=packet(600*252);p->feed(after.data(),after.size());assert(p->read(out));assert(out.flags&QueueGap);
    // A short final packet is held, never padded/emitted.
    p->feed(after.data(),37);assert(!p->read(out));
    auto malformed=std::make_unique<PacketStream>();std::array<uint8_t,4096> zeros{};
    malformed->feed(zeros.data(),zeros.size());assert(!malformed->read(out));assert(malformed->stats().malformed>0);
}
void gapTransferDiagnostics() {
    auto stream = std::make_unique<PacketStream>();
    auto bytes = sequence(4, 0xfffffc10u); // Next expected counter wraps to zero.
    const auto afterWrap = packet(17);
    bytes.insert(bytes.end(), afterWrap.begin(), afterWrap.end());
    stream->feed(bytes.data(), bytes.size());
    const auto first = stream->stats();
    assert(first.counterGapSamples == 17);
    assert(first.counterGapEvents == 1 && first.counterGapsWithinTransfer == 1);
    assert(first.lastCounterGap == 17);

    const auto across = packet(300);
    stream->feed(across.data(), 512);
    stream->feed(across.data() + 512, 512);
    const auto next = stream->stats();
    assert(next.counterGapSamples == 48);
    assert(next.counterGapEvents == 2 && next.counterGapsWithinTransfer == 1);
    assert((next.lastCounterGap >> 32) == 269 && uint32_t(next.lastCounterGap) == 300);

    stream->restart(true);
    assert(stream->stats().unknownGaps == 1 && stream->stats().unknownCounterJumps == 0);
    bytes = sequence(4);
    stream->feed(bytes.data(), bytes.size());
    const auto reset = packet(0);
    stream->feed(reset.data(), reset.size());
    assert(stream->stats().unknownGaps == 2 && stream->stats().unknownCounterJumps == 1);

    auto full = std::make_unique<PacketStream>();
    bytes = sequence(queuePackets);
    full->feed(bytes.data(), bytes.size());
    const uint32_t firstDropped = queuePackets * samplesPerPacket + 17;
    const auto dropped = packet(firstDropped);
    full->feed(dropped.data(), dropped.size());
    Block block;
    while (full->read(block)) {}
    const auto resumed = packet(firstDropped + samplesPerPacket);
    full->feed(resumed.data(), resumed.size());
    assert(full->read(block));
    assert(block.first == firstDropped + samplesPerPacket);
    assert((block.flags & (QueueGap | CounterGap)) == (QueueGap | CounterGap));
    assert(full->stats().droppedSamples == samplesPerPacket);
    assert(full->stats().counterGapSamples == 17);
}
struct FakeState { int opens=0, closes=0, starts=0, stops=0, controls=0, biasOffWrites=0; bool biasEnabled=false; std::vector<int> requests; };
class FakeTransport : public Transport {
public:
    FakeState& state; Identity id{0x1df7,0x3000,0x0300,true};
    std::array<uint32_t,16> tuner{};
    std::array<uint32_t,32> bridge{};
    int lastAlternate = -1;
    std::vector<std::array<uint16_t,5>> controlTrace;
    std::function<void()> onOpen, onControl; bool emit=true, dead=false, failControls=false, failFlush=false, startupGap=false; PacketStream* sink=nullptr;
    explicit FakeTransport(FakeState& s):state(s){}
    Identity open(int) override {state.opens++;if(onOpen)onOpen();return id;}
    int control(uint8_t type,uint8_t r,uint16_t v,uint16_t index,uint8_t*data,uint16_t n) override {
        state.controls++;state.requests.push_back(r);if(onControl)onControl();
        controlTrace.push_back({type,r,v,index,n});
        if (type == 0x40 && r == 0x41) {
            const uint32_t word = (uint32_t(index) << 8) | (v >> 8);
            const auto reg = v & 0x1f;
            bridge[reg] = word;
            if (reg == 9) tuner[word & 0x0f] = word;
        }
        if(data && (type & 0x80)) std::memset(data,0,n);
        const bool b = id.pid == 0x3050;
        if(type==0x40 && r==0x49 && (v>>8)==(b ? 0x12 : 0x13)) {
            if(v&(b ? 0x02 : 0x10)) ++state.biasOffWrites;
            else state.biasEnabled=true;
        }
        return failControls ? -1 : n;
    }
    int alternate(int a) override {assert(a==0||a==3);lastAlternate=a;return 0;}
    void start(PacketStream& p) override {sink=&p;state.starts++;if(emit){auto b=sequence(500);if(startupGap)for(int n=100;n<500;++n){uint32_t c=n*252+100;for(int k=0;k<4;++k)b[n*1024+k]=uint8_t(c>>(8*k));}p.feed(b.data(),b.size());}}
    int cleanupFlushes = 0;
    void flush(bool cleanup) override {
        if (cleanup) ++cleanupFlushes;
        if (failFlush) throw std::runtime_error("Injected flush error");
    }
    void stop() override {state.stops++;}
    bool gone() const override {return dead;}
    uint64_t errors() const override {return 0;}
    void close() override {state.closes++;}
};
void profileAndLifecycle() {
    FakeState s;auto bus=std::make_unique<FakeTransport>(s);Probe p(std::move(bus));
    rejects([&]{p.open(1,Profile::Unidentified,{});});assert(s.opens==0&&s.controls==0);
    p.open(1,Profile::QualifiedRsp1a,{});Block b;assert(p.read(b));assert(b.flags&Start);
    assert(!s.biasEnabled);assert(s.starts>=2);auto old=b.first+b.count;
    for(auto hz:{1000LL,59999999LL,60000000LL,120000000LL,250000000LL,420000000LL,1000000000LL,2000000000LL}) {
        p.configure({2000000,hz,3,40});assert(p.read(b));assert(b.first>=old);old=b.first+b.count;
        assert((b.flags&(Reconfigured|UnknownGap))==(Reconfigured|UnknownGap));
    }
    assert(!s.biasEnabled);
    rejects([&]{p.configure({1024000,100000000,3,50});});
    rejects([&]{p.configure({2048000,100000000,3,50});});
    rejects([&]{p.configure({2000000,1000000,7,50});});
    rejects([&]{p.configure({2000000,1500000000,9,50});});
    rejects([&]{p.configure({2000000,100000000,-1,50});});
    rejects([&]{p.configure({2000000,100000000,3,60});});
    p.cancel();rejects([&]{p.read(b);});p.close();p.close();assert(s.closes==1);
    rejects([&]{p.open(1,Profile::QualifiedRsp1a,{});});
    FakeState wrong;auto w=std::make_unique<FakeTransport>(wrong);w->id.pid=0x2500;Probe bad(std::move(w));
    rejects([&]{bad.open(1,Profile::QualifiedRsp1a,{});});assert(wrong.controls==0);bad.close();
}
void fmControls() {
    constexpr auto qualified = Profile::QualifiedRsp1a;
    FakeState s;
    auto bus = std::make_unique<FakeTransport>(s);
    Probe p(std::move(bus));
    for (auto invalid : {Config{1024000,100000000,3,50}, Config{2000000,87499999,3,50},
                         Config{2000000,108000001,3,50}, Config{2000000,100000000,2,50},
                         Config{2000000,100000000,3,49}}) {
        rejects([&]{p.openFm(1,qualified,invalid,false);});
    }
    rejects([&]{p.openFm(1,qualified,{},true);});
    rejects([&]{p.openFm(1,Profile::Unidentified,{},false);});
    assert(s.opens==0 && s.controls==0);
    p.openFm(1,qualified,{},false);
    Block b;
    assert(p.config()==Config{} && p.read(b) && (b.flags&Start));
    auto end = b.first+b.count;
    auto writes = s.controls, starts = s.starts;
    const auto gaps = p.stats().unknownGaps;
    p.configure(p.config());
    rejects([&]{p.configure({2000000,108000001,3,50});});
    rejects([&]{p.configure({2048000,100000000,3,50});});
    rejects([&]{p.configure({2000000,100000000,4,50});});
    rejects([&]{p.configure({2000000,100000000,3,40});});
    std::thread wrongOwner([&]{rejects([&]{p.configure({2000000,96000000,3,50});});});
    wrongOwner.join();
    assert(s.controls==writes && s.starts==starts && p.stats().unknownGaps==gaps);
    assert(p.read(b) && b.first==end && b.flags==0);
    end = b.first+b.count;
    for (auto center : {87500000LL,108000000LL}) {
        const Config next{2000000,center,3,50};
        p.configure(next);
        assert(p.config()==next);
        assert(p.read(b) && b.first>=end);
        assert((b.flags&(Reconfigured|UnknownGap))==(Reconfigured|UnknownGap));
        end = b.first+b.count;
    }
    writes = s.controls;
    p.cancel();
    rejects([&]{p.configure(p.config());});
    assert(s.controls==writes);
    p.close(); p.close();
    assert(s.closes==1 && s.biasOffWrites>0 && !s.biasEnabled);
    std::cout << "PASS FM tuple validation, retune retention, duplicate no-op, owner and cancel\n";
}
void defaultFmParity() {
    FakeState oldState, newState;
    auto oldBus = std::make_unique<FakeTransport>(oldState);
    auto newBus = std::make_unique<FakeTransport>(newState);
    auto* oldTrace = oldBus.get();
    auto* newTrace = newBus.get();
    Probe oldFm(std::move(oldBus)), expanded(std::move(newBus));
    const Config fm{2000000,92500000,3,50};
    oldFm.openFm(1,Profile::QualifiedRsp1a,fm,false);
    expanded.open(1,Profile::QualifiedRsp1a,fm);
    Block a,b;
    assert(oldFm.read(a) && expanded.read(b));
    assert(a.first==b.first && a.count==b.count && a.flags==b.flags && a.bytes==b.bytes);
    oldFm.close();
    expanded.close();
    assert(oldTrace->controlTrace==newTrace->controlTrace);
    std::cout << "PASS 92.5 MHz default FM: identical USB programming and first CS16 block\n";
}
void expandedRadioControls() {
    for (auto qualified : {Profile::QualifiedRsp1a, Profile::QualifiedRsp1b}) {
    const bool b = qualified == Profile::QualifiedRsp1b;
    const int64_t belowLnaBoundary = b ? 49999999 : 59999999;
    for (int rate : {2000000,5120000}) {
        FakeState state;
        auto bus = std::make_unique<FakeTransport>(state);
        if (b) bus->id.pid = 0x3050;
        auto* mock = bus.get();
        Probe probe(std::move(bus));
        rejects([&]{probe.open(1,qualified,{2400000,130875000,3,50});});
        rejects([&]{probe.open(1,qualified,{5120000,999,3,50});});
        rejects([&]{probe.open(1,qualified,{5120000,2000000001,3,50});});
        rejects([&]{probe.open(1,qualified,{2000000,belowLnaBoundary,7,50});});
        rejects([&]{probe.open(1,qualified,{2000000,1000000000,9,50});});
        rejects([&]{probe.open(1,qualified,{rate,130875000,3,19});});
        assert(state.opens == 0 && state.controls == 0);
        const Config initial{rate,rate==2000000 ? 92500000 : 130875000,3,50};
        probe.open(1,qualified,initial);
        const uint32_t expectedFilter = rate==2000000 ? 0xc000 : 0x10000;
        assert((mock->tuner[0] & 0x1c000) == expectedFilter);
        Block block;
        assert(probe.read(block) && (block.flags&Start));
        auto end = block.first+block.count;

        const Config gain{rate,initial.hz,9,20};
        probe.configure(gain);
        assert(probe.config()==gain && probe.read(block) && block.first>=end);
        assert((block.flags&(Reconfigured|UnknownGap))==(Reconfigured|UnknownGap));
        end = block.first+block.count;
        const auto writes = state.controls;
        probe.configure(gain);
        rejects([&]{probe.configure({rate,initial.hz,9,60});});
        rejects([&]{probe.configure({rate,belowLnaBoundary,9,20});});
        rejects([&]{probe.configure({rate,1000000000,9,20});});
        rejects([&]{probe.configure({rate==2000000 ? 5120000 : 2000000,130875000,9,20});});
        assert(state.controls==writes && probe.config()==gain);
        assert(probe.read(block) && block.first==end && block.flags==0);
        end = block.first+block.count;

        const Config retune{rate,rate==2000000 ? 144800000 : 137000000,9,20};
        probe.configure(retune);
        assert(probe.config()==retune && probe.read(block) && block.first>=end);
        assert((block.flags&(Reconfigured|UnknownGap))==(Reconfigured|UnknownGap));
        assert((mock->tuner[0] & 0x1c000) == expectedFilter);
        probe.configure({rate,retune.hz,0,59});
        assert(probe.config().lna==0 && probe.config().ifReduction==59);
        if (rate==5120000) {
            probe.configure({rate,118000000,0,59});
            assert(probe.config().hz==118000000 &&
                   probe.read(block) && (block.flags&Reconfigured));
        }
        probe.cancel();
        rejects([&]{probe.read(block);});
        probe.close();
        assert(state.closes==1 && state.biasOffWrites>0 && !state.biasEnabled);
    }
    }
    std::cout << "PASS RSP1A/B native 2.000/5.120 MS/s CS16, tuner filter, gain writes, retained retune gains and clock boundaries\n";
}
void failedFmRetune() {
    enum class Failure { Stop, RegisterWrite, Cancel };
    for (const auto failure : {Failure::Stop, Failure::RegisterWrite, Failure::Cancel}) {
        FakeState s;
        auto bus = std::make_unique<FakeTransport>(s);
        auto* raw = bus.get();
        Probe p(std::move(bus));
        p.openFm(1,Profile::QualifiedRsp1a,{},false);
        const Config before = p.config();
        bool stopSeen = false;
        raw->onControl = [&] {
            const int request = s.requests.back();
            if (request == sdrplay::device::rsp1a::kReqStop) {
                stopSeen = true;
                if (failure == Failure::Stop) raw->failControls = true;
            }
            if (stopSeen && request == sdrplay::device::rsp1a::kReqStart && failure == Failure::Cancel)
                p.cancel();
            if (stopSeen && request == 0x41 && failure == Failure::RegisterWrite)
                raw->failControls = true;
        };
        rejects([&]{p.configure({2000000,91500000,3,50});});
        assert(stopSeen && s.closes==1 && p.config()==before && !s.biasEnabled);
        Block b;
        rejects([&]{p.read(b);});
        rejects([&]{p.configure(before);});
        p.close();
        assert(s.closes==1);
    }
    std::cout << "PASS failed write and interrupted restart retire FM session without committing tuple\n";
}
void cancellationAndFirmware() {
    FakeState s;auto t=std::make_unique<FakeTransport>(s);auto* raw=t.get();Probe p(std::move(t));
    raw->onOpen=[&]{p.cancel();};rejects([&]{p.open(1,Profile::QualifiedRsp1a,{});});p.close();assert(s.controls==0);
    FakeState early;auto a=std::make_unique<FakeTransport>(early);auto* ar=a.get();Probe init(std::move(a));
    ar->onControl=[&]{init.cancel();};rejects([&]{init.open(1,Profile::QualifiedRsp1a,{});});init.close();
    FakeState partial;
    auto partialBus = std::make_unique<FakeTransport>(partial);
    auto* partialRaw = partialBus.get();
    Probe partialStart(std::move(partialBus));
    partialRaw->onControl = [&] {
        if (partial.requests.back() == sdrplay::device::rsp1a::kReqStart) partialStart.cancel();
    };
    rejects([&]{ partialStart.open(1, Profile::QualifiedRsp1a, {}); });
    assert(partial.requests.back() == sdrplay::device::rsp1a::kReqStop);
    partialStart.close();
    assert(partialRaw->cleanupFlushes == 1 && partial.closes == 1);

    FakeState fw;auto f=std::make_unique<FakeTransport>(fw);f->id.bcd=0x0200;Probe upload(std::move(f));
    upload.uploadFirmware(1,Profile::QualifiedRsp1a);
    assert((fw.requests==std::vector<int>{0x44,0x41,0x40}));assert(fw.closes==1);
    FakeState rom;auto r=std::make_unique<FakeTransport>(rom);r->id.bcd=0x0200;Probe normal(std::move(r));
    rejects([&]{normal.open(1,Profile::QualifiedRsp1a,{});});assert(rom.controls==0);normal.close();
    FakeState deny;auto d=std::make_unique<FakeTransport>(deny);d->id.bulk81Alt3=false;Probe endpoints(std::move(d));
    rejects([&]{endpoints.open(1,Profile::QualifiedRsp1a,{});});assert(deny.controls==0);endpoints.close();
    for(bool flush:{false,true}) {
        FakeState err;auto e=std::make_unique<FakeTransport>(err);e->failFlush=flush;e->failControls=!flush;
        Probe failing(std::move(e));rejects([&]{failing.open(1,Profile::QualifiedRsp1a,{});});failing.close();
        assert(err.closes==1); // Includes flush errors ignored by upstream init's return code.
    }
}
void splitStartupGaps() {
    FakeState state;auto t=std::make_unique<FakeTransport>(state);auto* bus=t.get();bus->startupGap=true;Probe p(std::move(t));
    p.open(1,Profile::QualifiedRsp1a,{});assert(p.startupCounterGaps()==200);assert(p.stats().counterGapSamples==200);
    Block b;assert(p.read(b));auto raw=packet(500*252+300);bus->sink->feed(raw.data(),raw.size());
    assert(p.startupCounterGaps()==200);assert(p.stats().counterGapSamples==400);p.close();
}
void rsp1bFirstProbe() {
    constexpr auto b = Profile::QualifiedRsp1b;
    const Config initial{2000000,92500000,3,50};
    const Config next{2000000,100400000,3,50};
    for (auto pid : {0x3000,0x2500}) {
        FakeState s; auto bus=std::make_unique<FakeTransport>(s); bus->id.pid=pid;
        Probe p(std::move(bus)); rejects([&]{p.open(1,b,initial);});
        assert(s.controls==0 && s.starts==0); p.close();
    }
    FakeState wrong; auto w=std::make_unique<FakeTransport>(wrong); w->id.pid=0x3050;
    Probe wrongModel(std::move(w)); rejects([&]{wrongModel.open(1,Profile::QualifiedRsp1a,initial);});
    assert(wrong.controls==0); wrongModel.close();
    for (bool endpoint : {false,true}) {
        FakeState s; auto bus=std::make_unique<FakeTransport>(s); bus->id.pid=0x3050;
        bus->id.bulk81Alt3=endpoint; if(endpoint) bus->id.bcd=0x9999;
        Probe probe(std::move(bus)); rejects([&]{probe.open(1,b,initial);});
        assert(s.controls==0 && s.starts==0); probe.close();
    }
    FakeState s; auto bus=std::make_unique<FakeTransport>(s); bus->id.pid=0x3050;
    Probe p(std::move(bus));
    for (auto invalid : {Config{5120000,130000000,3,50}, Config{2000000,144800000,3,50},
                         Config{2000000,92500000,4,50}, Config{2000000,92500000,3,40}}) {
        rejects([&]{p.openFm(1,b,invalid,false);});
    }
    rejects([&]{p.openFm(1,b,initial,true);});
    assert(s.opens==0 && s.controls==0);
    p.openFm(1,b,initial,false);
    Block block; assert(p.read(block) && (block.flags&Start));
    const auto old=block.first+block.count;
    const auto controls=s.controls;
    p.configure(initial); assert(s.controls==controls);
    rejects([&]{p.configure({2000000,144800000,3,50});});
    rejects([&]{p.configure({2000000,92500000,3,49});});
    assert(s.controls==controls && p.config()==initial);
    p.configure(next);
    assert(p.config()==next && p.read(block) && block.first>=old &&
           (block.flags&Reconfigured) && (block.flags&UnknownGap));
    p.cancel(); rejects([&]{p.read(block);}); p.close(); p.close();
    assert(s.closes==1 && s.biasOffWrites>0 && !s.biasEnabled);
    for (bool rom : {true,false}) {
        FakeState f; auto t=std::make_unique<FakeTransport>(f); t->id.pid=0x3050;
        if (rom) t->id.bcd=0x0200;
        Probe probe(std::move(t));
        if (rom) {
            rejects([&]{probe.open(1,b,initial);}); assert(f.controls==0); probe.close();
        } else {
            rejects([&]{probe.uploadFirmware(1,b);}); assert(f.controls==0); probe.close();
        }
    }
    FakeState f; auto t=std::make_unique<FakeTransport>(f); t->id.pid=0x3050; t->id.bcd=0x0200;
    Probe upload(std::move(t)); upload.uploadFirmware(1,b);
    assert((f.requests==std::vector<int>{0x44,0x41,0x40}) && f.closes==1 && f.starts==0);
    FakeState failure; auto e=std::make_unique<FakeTransport>(failure); e->id.pid=0x3050; e->failControls=true;
    Probe failing(std::move(e)); rejects([&]{failing.open(1,b,initial);}); failing.close();
    assert(failure.closes==1 && !failure.biasEnabled);
    std::cout<<"PASS RSP1B explicit profile, FM-only tuple, bias-off GPIO, retune/gap, ROM and failure cleanup\n";
}
void rsp1bWiderDiagnostic() {
    constexpr auto profile = Profile::QualifiedRsp1b;
    FakeState s; auto bus=std::make_unique<FakeTransport>(s); bus->id.pid=0x3050;
    Probe p(std::move(bus));
    for (auto invalid : {Config{5120000,1090000000,9,50}, Config{2000000,49999999,7,50},
                         Config{2000000,1000000000,9,50}, Config{2000000,92500000,3,19},
                         Config{2000000,92500000,3,60}, Config{2000000,999,3,50},
                         Config{2000000,2000000001,3,50}}) {
        rejects([&]{p.open(1,profile,invalid);});
    }
    assert(s.opens==0 && s.controls==0);
    p.open(1,profile,{2000000,92500000,3,50});
    Block block; assert(p.read(block) && (block.flags&Start));
    auto end=block.first+block.count;
    for (const Config c : {Config{2000000,1000,3,50}, Config{2000000,14200000,6,20}, Config{2000000,49999999,6,59},
                          Config{2000000,50000000,9,50}, Config{2000000,145800000,9,37},
                          Config{2000000,350000000,3,50}, Config{2000000,438475000,9,50},
                          Config{2000000,999999999,9,50}, Config{2000000,1000000000,8,50},
                          Config{2000000,1090000000,3,50}, Config{2000000,2000000000,8,59}}) {
        p.configure(c);
        assert(p.config()==c && p.read(block) && block.first>=end &&
               (block.flags&Reconfigured) && (block.flags&UnknownGap));
        end=block.first+block.count;
    }
    const auto writes=s.controls;
    rejects([&]{p.configure({2000000,1090000000,9,50});});
    rejects([&]{p.configure({5120000,130000000,3,50});});
    assert(s.controls==writes);
    p.close();
    assert(s.closes==1 && s.biasOffWrites>0 && !s.biasEnabled);
    std::cout<<"PASS RSP1B wider diagnostic, HF/VHF/UHF/microwave, model-specific LNA limits and discontinuities\n";
}
void autoIfController() {
    for (int rate : {2000000,5120000}) {
        AutoIf agc;
        Block b; b.count=maxComplex;
        auto level = [&](int16_t amplitude) {
            for (size_t i=0;i<size_t(b.count)*4;i+=2) {
                b.bytes[i]=uint8_t(amplitude);
                b.bytes[i+1]=uint8_t(uint16_t(amplitude)>>8);
            }
        };
        auto decision = [&](int maxBlocks) {
            for (int i=0;i<maxBlocks;++i) {
                int next=agc.evaluate(b,false);
                if (next>=0) return next;
            }
            return -1;
        };
        const int window=(rate/5+maxComplex-1)/maxComplex;
        agc.reset(false,rate,50,false);level(-32768);
        assert(decision(window*2)==-1 && agc.state==AutoIf::Manual);
        agc.reset(true,rate,57,false);
        assert(decision(window-1)==-1 && decision(1)==59);
        agc.issued(59,true);
        assert(agc.state==AutoIf::Pending && agc.confirmed==57);
        agc.observe(false);assert(agc.state==AutoIf::Pending);
        agc.observe(true);assert(agc.state==AutoIf::Tracking && agc.confirmed==59 && agc.acks==1);
        assert(decision(window*2)==-1); // saturation at maximum reduction
        level(8192);assert(decision(window*6)==-1);
        level(0);assert(decision(window*5-1)==-1 && decision(1)==58);
        agc.issued(58,false);agc.observe(false);assert(agc.confirmed==58);
        agc.reset(true,rate,20,false);assert(decision(window*6)==-1); // minimum
        agc.reset(true,rate,50,false);level(32764);
        assert(decision(window)==56);agc.issued(56,true);
        assert(decision((rate+maxComplex-1)/maxComplex)==-1);
        assert(agc.state==AutoIf::Held && agc.confirmed==50 && agc.holds==1);
        agc.observe(true);assert(agc.state==AutoIf::Held && agc.acks==0);
        agc.reset(true,rate,50,false);agc.observe(true);
        assert(agc.state==AutoIf::Held); // unsolicited toggle
        agc.reset(true,rate,50,false);assert(decision(window-1)==-1);
        b.flags=CounterGap;assert(decision(1)==-1);b.flags=0;
        assert(decision(window-1)==-1 && decision(1)==56);
    }
    std::cout<<"PASS Auto IF peak/headroom, time windows, both clamps, pending/timeout and gap reset\n";
}
void liveAutoIf() {
    for (auto profile : {Profile::QualifiedRsp1a,Profile::QualifiedRsp1b})
    for (int rate : {2000000,5120000}) {
        FakeState s; auto bus=std::make_unique<FakeTransport>(s);auto* raw=bus.get();
        if(profile==Profile::QualifiedRsp1b) raw->id.pid=0x3050;
        Probe p(std::move(bus));const Config config{rate,130875000,3,50,true};
        p.open(1,profile,config);
        Block b;uint64_t end=0;
        while(p.stats().queued) {assert(p.read(b));end=b.first+b.count;}
        const int starts=s.starts, stops=s.stops, writes=s.controls;
        const auto gaps=p.stats().unknownGaps;
        uint32_t index=500*252;
        auto feed = [&](bool toggle, int16_t rawLevel, bool gap=false) {
            if(gap) index+=252;
            for(int n=0;n<16;++n) {
                auto pkt=packet(index);index+=252;
                if(toggle) pkt[5]=0x20;
                for(size_t i=16;i<pkt.size();i+=2) {
                    pkt[i]=uint8_t(rawLevel);
                    pkt[i+1]=uint8_t(uint16_t(rawLevel)>>8);
                }
                raw->sink->feed(pkt.data(),pkt.size());
            }
            assert(p.read(b));assert(b.first==(gap?end+252:end));
            assert(b.flags==(gap?uint32_t(CounterGap):0u));end=b.first+b.count;
        };
        for(int i=0;i<300 && p.autoIf().writes==0;++i) feed(false,8191);
        assert(p.autoIf().writes==1 && p.autoIf().commanded==56 && p.autoIf().confirmed==50);
        assert(p.autoIf().state==AutoIf::Pending && s.controls>writes);
        const auto firstWrites=s.controls;
        for(int i=0;i<10;++i) feed(false,8191);
        assert(s.controls==firstWrites && p.autoIf().acks==0);
        feed(true,8191);
        assert(p.autoIf().acks==1 && p.autoIf().confirmed==56);
        for(int i=0;i<300 && p.autoIf().writes==1;++i) feed(true,8191);
        assert(p.autoIf().writes==2 && p.autoIf().commanded==59);
        feed(false,8191,true); // lost interval while awaiting ack -> hold conservatively
        assert(p.autoIf().state==AutoIf::Held && p.autoIf().confirmed==56);
        const auto heldWrites=s.controls;
        for(int i=0;i<300;++i) feed(false,0);
        assert(s.controls==heldWrites && s.starts==starts && s.stops==stops);
        assert(p.stats().unknownGaps==gaps && p.stats().droppedSamples==0 && !s.biasEnabled);
        p.configure({rate,131625000,3,50,true});
        assert(p.autoIf().state==AutoIf::Tracking && p.autoIf().writes==0 && p.autoIf().confirmed==50);
        assert(p.read(b) && (b.flags&Reconfigured) && (b.flags&UnknownGap));
        p.configure({rate,131625000,3,50,false});
        assert(p.read(b) && p.autoIf().state==AutoIf::Manual);
        p.cancel();rejects([&]{p.read(b);});p.close();
        assert(!s.biasEnabled && s.closes==1);
    }
    std::cout<<"PASS RSP1A/B Auto IF at 2.000/5.120 MS/s: real protocol writes, packet toggle ack, hold on gap, no restart/clock change, retune and manual restore\n";
}
void concurrentQueue() {
    auto p=std::make_unique<PacketStream>();std::atomic<bool> done{false};
    std::thread producer([&]{for(uint32_t n=0;n<20000;++n){auto b=packet(n*252);p->feed(b.data(),b.size());}done=true;});
    Block b;uint64_t consumed=0,last=0;
    while(!done||p->stats().queued) {if(p->read(b)){assert(b.first>=last);last=b.first+b.count;consumed+=b.count;}else std::this_thread::yield();}
    producer.join();assert(consumed+p->stats().droppedSamples==20000ull*252);
}

class ClockWitness : public sdr::IqConsumer {
public:
    sdr::ConsumerSpec spec() const override { return {}; }
    void process(const sdr::cf32* iq, const sdr::BlockMeta& block) override {
        std::lock_guard<std::mutex> lock(mutex);
        meta = block;
        firstSample = iq[0];
        ready = true;
        changed.notify_one();
    }
    void expect(const Block& source, const Config& config, bool boundary) {
        std::unique_lock<std::mutex> lock(mutex);
        assert(changed.wait_for(lock, std::chrono::seconds(2), [&]{ return ready; }));
        assert(meta.sourceFormat == sdr::IqFormat::CS16_LE && meta.sampleRate == uint32_t(config.rate));
        assert(meta.centerHz == config.hz && meta.first == source.first && meta.count == source.count);
        assert(meta.discontinuity == boundary);
        const auto sample = [&](size_t i) {
            return int16_t(uint16_t(source.bytes[i]) | (uint16_t(source.bytes[i+1]) << 8)) / 32768.0f;
        };
        assert(firstSample == sdr::cf32(sample(0), sample(2)));
        ready = false;
    }
private:
    std::mutex mutex;
    std::condition_variable changed;
    sdr::BlockMeta meta{};
    sdr::cf32 firstSample{};
    bool ready = false;
};

void checkProgramming(const FakeTransport& bus, const Probe& probe, const Config& config) {
    const bool wide = config.rate == 5120000;
    assert(probe.config() == config && probe.tunerBandwidthHz() == (wide ? 5000000 : 1536000));
    // Decode the values sent over USB independently of OpenRSP's calculation.
    assert(bus.lastAlternate == 3 && bus.bridge[7] == (wide ? 0x94u : 0x14u));
    assert((bus.tuner[0] & 0x1f000) == (wide ? 0x13000u : 0xf000u));
    if (config.hz == 1090000000) assert(bus.tuner[0] == (wide ? 0x53500u : 0x4f500u));
    const uint32_t pll = bus.bridge[3];
    const unsigned divider = 2 + 2 * ((pll >> 2) & 0x1f);
    const double multiplier = ((pll >> 7) & 0x1f) + bus.bridge[4] / 1048576.0;
    const double programmedHz = 24000000.0 * multiplier / (12 * divider);
    assert(std::abs(programmedHz - config.rate) < 1.0);
    // Reconstruct RF from the transmitted tuner PLL words and the band's LO arrangement.
    const auto hz = config.hz;
    const int loDivider = hz < 60000000 ? 16 : hz < 120000000 ? 32 :
                          hz < 420000000 ? 16 : hz < 1000000000 ? 4 : 2;
    int firstLoHz = 0;
    if (hz < 60000000) firstLoHz = 120000000;
    if (hz >= 250000000 && hz < 420000000)
        firstLoHz = hz < 375000000 ? -120000000 : hz < 395000000 ? -144000000 : -168000000;
    const unsigned whole = (bus.tuner[2] >> 16) & 63;
    const unsigned frac = (bus.tuner[2] >> 4) & 4095;
    const unsigned afc = (bus.tuner[3] >> 4) & 4095;
    const double vcoHz = 96000000.0 * whole + 32000.0 * frac + 7.8125 * afc;
    assert(std::abs(vcoHz / loDivider - firstLoHz - hz) < 8.0);
}

void acquisitionMatrix() {
    // Sample each OpenRSP analog band, first-LO change, gain limit and previous wide-mode edge.
    std::set<int64_t> centers{1000, 14200000, 27000000, 92500000, 130875000, 145800000,
        162000000, 350000000, 403000000, 438475000, 868300000, 1090000000, 1575420000, 2000000000};
    for (int64_t boundary : {500000, 2000000, 11999000, 12000000, 29999000, 30000000,
            50000000, 60000000, 118000000, 120000000, 137000000, 250000000, 300000000,
            375000000, 380000000, 395000000, 420000000, 1000000000})
        for (int delta : {-1, 0, 1}) centers.insert(boundary + delta);

    for (auto profile : {Profile::QualifiedRsp1a, Profile::QualifiedRsp1b}) {
        for (int rate : {5120000, 2000000}) {
            FakeState state;
            auto bus = std::make_unique<FakeTransport>(state);
            if (profile == Profile::QualifiedRsp1b) bus->id.pid = 0x3050;
            auto* wire = bus.get();
            Probe probe(std::move(bus));
            Config config{rate,1090000000,8,50};
            probe.open(1, profile, config);
            checkProgramming(*wire, probe, config);
            sdr::IqPool pool(sdr::IqPool::Config::forDepth(rate, maxComplex, std::chrono::milliseconds(100)));
            auto witness = std::make_shared<ClockWitness>();
            assert(pool.attach(witness).status == sdr::IqPool::AttachStatus::Attached);
            Block block;
            uint64_t end = 0;
            uint32_t generation = 1;
            auto publish = [&](bool boundary) {
                assert(probe.read(block));
                assert(boundary ? block.flags != 0 : block.flags == 0 && block.first == end);
                assert(block.first >= end);
                const sdr::InputMeta meta{block.first, uint32_t(rate), config.hz, generation, block.flags != 0};
                assert(pool.pushCs16(block.bytes.data(), block.count*4, block.count, meta) == sdr::IqPool::Push::Published);
                witness->expect(block, config, boundary);
                end = block.first + block.count;
            };
            publish(true);
            publish(false);
            // Drain the synthetic USB startup burst, then place a known hole on the source clock.
            while (probe.stats().queued != 0) publish(false);
            auto packetAfterGap = sequence(4, 500 * samplesPerPacket + 37);
            wire->sink->feed(packetAfterGap.data(), packetAfterGap.size());
            const auto beforeGap = end;
            publish(true);
            assert(block.first == beforeGap + 37 && (block.flags & CounterGap));
            assert(probe.stats().counterGapSamples == 37);

            for (auto center : centers) {
                const int lowLimit = profile == Profile::QualifiedRsp1b ? 50000000 : 60000000;
                const int maxLna = center < lowLimit ? 6 : center >= 1000000000 ? 8 : 9;
                config = {rate,center,maxLna,50};
                probe.configure(config);
                checkProgramming(*wire, probe, config);
                ++generation;
                publish(true);
                assert((block.flags & (Reconfigured | UnknownGap)) == (Reconfigured | UnknownGap));
                publish(false);
            }
            assert(pool.stop(std::chrono::seconds(2)) == sdr::IqPool::Completion::Complete);
            probe.cancel();
            probe.close();
            assert(state.closes == 1 && state.biasOffWrites > 0 && !state.biasEnabled);
            std::cout << "PASS RSP1" << (profile == Profile::QualifiedRsp1b ? "B" : "A") << " " << rate
                      << " Hz: 1090 MHz cold open, " << centers.size()
                      << " RF centers, USB rate/filter words, CS16 pool clock and discontinuities\n";
        }
    }
}
}
// Host tests inject transports; this factory deliberately cannot open a physical device.
namespace zare::rsp { std::unique_ptr<Transport> usbTransport(std::atomic<bool>&) { throw std::logic_error("No host USB"); } }
int main(){splitAndPrecision();gapsAndBounds();gapTransferDiagnostics();profileAndLifecycle();fmControls();defaultFmParity();expandedRadioControls();failedFmRetune();cancellationAndFirmware();splitStartupGaps();rsp1bFirstProbe();rsp1bWiderDiagnostic();autoIfController();liveAutoIf();concurrentQueue();acquisitionMatrix();
    std::cout<<"PASS: packet boundaries/precision, 64-bit clocks/gaps, queue overflow/concurrency, profile gate, protocol band/rate/gain, firmware and lifecycle\n";}
