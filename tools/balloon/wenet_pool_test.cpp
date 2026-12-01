// SPDX-License-Identifier: GPL-3.0-or-later
#include "../../app/src/main/cpp/consumers/wenet_pool_consumer.h"
#include "../../app/src/main/cpp/pool/iq_pool.h"
#include <fstream>
#include <cassert>
#include <iostream>
#include <chrono>
using namespace sdr;
int main(int argc,char**argv) {
    assert(argc==6);
    std::string name=argv[1];const bool automatic=name.rfind("auto-",0)==0;
    if(automatic)name=name.substr(5);
    const auto expectedProfile=name=="horus"?balloon::WenetProfile::Horus:(name=="classic"?balloon::WenetProfile::Classic:balloon::WenetProfile::V2);
    const auto profile=automatic?balloon::WenetProfile::Auto:expectedProfile;
    const uint32_t rate=std::stoul(argv[2]);const bool cs16=std::string(argv[3])=="cs16";
    const int64_t center=434000000;
    IqPool pool({16,16384,2,1});
    auto consumer=std::make_shared<WenetPoolConsumer>(balloon::WenetConfig{profile,rate,0,double(rate)},center,16);
    const auto attached=pool.attach(consumer);assert(attached.status==IqPool::AttachStatus::Attached);
    std::ifstream in(argv[4],std::ios::binary);std::ofstream out(argv[5],std::ios::binary);
    std::array<cf32,4096> iq;std::array<uint8_t,16384> bytes;
    uint64_t first=0,packets=0;WenetPoolBatch batch;
    while(in.read(reinterpret_cast<char*>(iq.data()),sizeof(iq)) || in.gcount()) {
        const uint32_t count=in.gcount()/sizeof(cf32);
        for(uint32_t i=0;i<count;i++)for(int q=0;q<2;q++) {
            const float v=std::clamp((q?iq[i].imag():iq[i].real())*.2f,-.99f,.99f);
            if(cs16) {const int16_t x=std::lround(v*32768);bytes[4*i+2*q]=x&255;bytes[4*i+2*q+1]=uint16_t(x)>>8;}
            else bytes[2*i+q]=uint8_t(std::lround((v+1)*127.5f));
        }
        InputMeta meta{first,rate,center,1,false};
        const auto result=cs16?pool.pushCs16(bytes.data(),count*4,count,meta):pool.pushCu8(bytes.data(),count*2,count,meta);
        assert(result==IqPool::Push::Published);first+=count;
        const auto deadline=std::chrono::steady_clock::now()+std::chrono::seconds(5);
        for(;;) {
            const auto seq=consumer->outputSignal().sequence();
            while(consumer->read(batch))for(uint32_t i=0;i<batch.count;i++) {
                assert(batch.profiles[i]==int(expectedProfile));
                assert(batch.selected==int(expectedProfile) && batch.activeMask==(1u<<int(expectedProfile)) && batch.verifiedLock);
                assert(consumer->current(batch.epoch));out.write(reinterpret_cast<char*>(batch.packets[i].bytes.data()),256);++packets;
            }
            const auto progress=consumer->progress();if(progress && progress->through>=first)break;
            assert(std::chrono::steady_clock::now()<deadline);consumer->outputSignal().wait(seq,1000);
        }
    }
    while(consumer->read(batch))for(uint32_t i=0;i<batch.count;i++){out.write(reinterpret_cast<char*>(batch.packets[i].bytes.data()),256);++packets;}
    assert(consumer->stats().overflowBlocks==0 && consumer->stats().rejectedBlocks==0);
    const auto old=consumer->epoch();consumer->retire();assert(!consumer->current(old));
    assert(pool.detach(attached.handle,std::chrono::seconds(2))==IqPool::Completion::Complete);
    assert(pool.stop(std::chrono::seconds(2))==IqPool::Completion::Complete);
    // Deterministic queue overflow/gap/reconfigure/retire without thread races.
    WenetPoolConsumer direct({profile,rate,0,double(rate)},center,1);
    BlockMeta meta;meta.first=0;meta.sampleRate=rate;meta.centerHz=center;meta.generation=1;meta.count=4096;
    iq.fill({0,0});direct.reconfigure(meta);direct.process(iq.data(),meta);auto epoch=direct.epoch();
    meta.first+=meta.count;direct.process(iq.data(),meta);
    assert(direct.stats().overflowBlocks==1 && !direct.current(epoch) && !direct.read(batch));
    direct.gap({1,1,SampleRange{8192,9000},0,{},{},false});
    assert(direct.stats().knownMissingComplex==808);
    meta.first=9000;direct.process(iq.data(),meta);assert(direct.read(batch));
    epoch=batch.epoch;meta.generation=2;direct.reconfigure(meta);assert(!direct.current(epoch));
    direct.retire();assert(!direct.current(direct.epoch()));
    std::cout<<"PASS pool "<<(cs16?"CS16":"CU8")<<" packets="<<packets<<"; signal wait, progress, overflow, gaps, reconfigure, retire/detach\n";
}
