// Synthetic drifting RF through the real pool and VFO. Input is independent Robot36 PCM.
#include "consumers/vfo_consumer.h"
#include "pool/iq_pool.h"
#include <fstream>
#include <iostream>
#include <thread>
#include <vector>
#include <cmath>
#include <cstring>
using namespace sdr;
using namespace std::chrono_literals;
#define CHECK(x) do { if(!(x)) { std::cerr << "check failed line " << __LINE__ << ": " << #x << '\n'; return 1; } } while(false)
int main(int argc, char** argv) {
    if (argc != 5 && argc != 6) return 2;
    const bool stationary = argc == 6 && std::string(argv[5]) == "stationary";
    const bool replay = argc == 6 && std::string(argv[5]) == "replay";
    const uint32_t rate = std::stoul(argv[1]); const bool cs16 = std::string(argv[2]) == "cs16";
    std::ifstream in(argv[3], std::ios::binary); std::ofstream out(argv[4],std::ios::binary);
    CHECK(in && out);
    in.seekg(0,std::ios::end); const auto bytes=in.tellg();in.seekg(0);
    std::vector<float> audio;
    if (!replay) { audio.resize(size_t(bytes)/sizeof(float)); in.read(reinterpret_cast<char*>(audio.data()),bytes); }
    std::ofstream raw;
    if (const char* path = std::getenv("ZARE_TEST_RAW_IQ")) raw.open(path, std::ios::binary);
    constexpr uint32_t block=8192;
    constexpr int64_t center=145800000;
    const auto config=IqPool::Config::forDepth(rate,block,150ms);
    IqPool pool(config);
    auto vfo=std::make_shared<VfoConsumer>(center,1,VfoSettings{VfoMode::Nfm,80000,25000,false,-120},config.slots);
    auto attached=pool.attach(vfo);CHECK(attached.status==IqPool::AttachStatus::Attached);
    std::vector<uint8_t> iq(block*(cs16?4:2));
    constexpr double pi=3.14159265358979323846;
    double phase=0;uint64_t first=0,offered=0,nextPcm=0,updates=0;int lastSecond=-1;double offset=80000;
    const uint64_t total=replay ? uint64_t(bytes)/(cs16?4:2) : uint64_t((audio.size()/16000.0+1)*rate);
    const auto started=std::chrono::steady_clock::now();
    while(first<total) {
        const int second=int(first*10/rate);
        if(second!=lastSecond) {
            lastSecond=second;offset=stationary ? 80000 : 80000+3500*std::cos(second*pi/400);
            CHECK(vfo->trackOffset(1,1,offset));++updates;
            CHECK(!vfo->trackOffset(2,1,offset));CHECK(!vfo->trackOffset(1,2,offset));
        }
        const uint32_t count=uint32_t(std::min(uint64_t(block),total-first));
        if (replay) {in.read(reinterpret_cast<char*>(iq.data()),count*(cs16?4:2));CHECK(in.good());}
        else for(uint32_t i=0;i<count;++i) {
            const double sample=(first+i)*16000.0/rate;const auto index=size_t(sample);
            const double value=index+1<audio.size()? audio[index]+(audio[index+1]-audio[index])*(sample-index):0;
            phase=std::remainder(phase+2*pi*((stationary ? 80000 : 80000+3500*std::cos((first+i)*pi/(40.0*rate)))+2500*value)/rate,2*pi);
            const float re=0.7f*float(std::cos(phase)), im=0.7f*float(std::sin(phase));
            if(cs16) { const int16_t r=int16_t(std::lround(re*32767)),j=int16_t(std::lround(im*32767));std::memcpy(iq.data()+i*4,&r,2);std::memcpy(iq.data()+i*4+2,&j,2); }
            else { iq[i*2]=uint8_t(std::lround(127.5+127.5*re));iq[i*2+1]=uint8_t(std::lround(127.5+127.5*im)); }
        }
        if (raw.is_open()) raw.write(reinterpret_cast<char*>(iq.data()),count*(cs16?4:2));
        const auto pushed=cs16?pool.pushCs16(iq.data(),count*4,count,{first,rate,center,1,false}):pool.pushCu8(iq.data(),count*2,count,{first,rate,center,1,false});
        CHECK(pushed==IqPool::Push::Published);++offered;first+=count;
        const auto deadline=std::chrono::steady_clock::now()+5s;
        while(true) { const auto stats=pool.consumerStats(attached.handle);if(stats && stats->blocks==offered)break;CHECK(std::chrono::steady_clock::now()<deadline);std::this_thread::sleep_for(50us); }
        VfoPcmBlock frame;
        while(vfo->read(1,1,frame)) {
            CHECK(frame.firstPcm==nextPcm);CHECK(frame.revision==1);CHECK(!frame.boundary.gap);
            out.write(reinterpret_cast<const char*>(frame.raw.data()),frame.count*sizeof(float));nextPcm+=frame.count;
        }
    }
    CHECK(updates>=360);CHECK(vfo->stats().poolSkippedBlocks==0);CHECK(vfo->stats().outputDroppedPcm==0);
    // A normal revision change retires old NCO authorization.
    CHECK(vfo->configure(1,{VfoMode::Nfm,0,25000,false,-120})==2);
    CHECK(!vfo->trackOffset(1,1,10));CHECK(vfo->trackOffset(1,2,10));
    CHECK(pool.stop(2s)==IqPool::Completion::Complete);
    CHECK(out.good());
    std::cout<<"rate="<<rate<<" format="<<(cs16?"CS16":"CU8")<<" updates="<<updates<<" pcm="<<nextPcm<<" gaps=0 drops=0 revisions=1 runtime="<<std::chrono::duration<double>(std::chrono::steady_clock::now()-started).count()<<"s\n";
}
