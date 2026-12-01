// SPDX-License-Identifier: GPL-3.0-or-later
#include <chrono>
#include "../../native/wenet/wenet_modem.h"
#include <fstream>
#include <iostream>
#include <cassert>
#include <string>
using namespace sdr::balloon;
int main(int argc,char** argv) {
    assert(argc>=6);
    const bool classic=std::string(argv[2])=="classic";
    const auto profile=classic?WenetProfile::Classic:WenetProfile::V2;
    uint32_t rate=std::stoul(argv[3]);
    std::ifstream input(argv[4],std::ios::binary);
    std::ofstream output(argv[5],std::ios::binary);
    if(std::string(argv[1])=="soft") {
        WenetFramer framer(profile); WenetStats stats{}; WenetPacket packet{};float value;
        while(input.read(reinterpret_cast<char*>(&value),4)) {
            if(framer.push(value,packet,stats)) output.write(reinterpret_cast<char*>(packet.bytes.data()),256);
        }
        std::cout<<"{\"packets\":"<<stats.packets<<",\"fecFailures\":"<<stats.fecFailures
                 <<",\"parityUnconverged\":"<<stats.parityUnconverged<<",\"crcFailures\":"<<stats.crcFailures<<",\"correctedBits\":"<<stats.correctedBits<<"}\n";
        return 0;
    }
    std::vector<std::complex<float>> iq;
    std::complex<float> sample;
    while(input.read(reinterpret_cast<char*>(&sample),sizeof(sample))) iq.push_back(sample);
    const double tune=argc>6?std::stod(argv[6]):0;
    WenetModem modem({profile,rate,tune,double(rate)});
    const bool convert=std::string(argv[1])=="convert";
    if(convert) {
        sdr::rate_conversion::Converter<std::complex<float>> converter({rate,modem.processingRate(),127,WenetModem::passband(profile)});
        std::complex<double> nco{1,0},shift{1,0};
        const auto step=std::polar(1.,-2*3.14159265358979323846*tune/rate);
        const auto shiftStep=std::polar(1.,3.14159265358979323846/2);
        uint64_t n=0;
        for(auto x:iq) {
            ++n; auto tuned=x*std::complex<float>(nco); nco*=step;
            if((n&4095)==0) nco/=std::abs(nco);
            std::complex<float> y;
            if(converter.push(tuned,y)) {
                y*=std::complex<float>(shift); shift*=shiftStep;
                output.write(reinterpret_cast<char*>(&y),sizeof(y));
            }
        }
        return 0;
    }
    if(std::string(argv[1])=="bench") {
        WenetPacket packet{};
        auto start=std::chrono::steady_clock::now();
        for(size_t pos=0;pos<iq.size();) {
            auto n=std::min(size_t(4096),iq.size()-pos);
            modem.push(iq.data()+pos,n,pos);pos+=n;
            while(modem.pop(packet)) {}
        }
        modem.finish();
        double seconds=std::chrono::duration<double>(std::chrono::steady_clock::now()-start).count();
        std::cout<<"{\"processingSeconds\":"<<seconds<<",\"iqSeconds\":"<<double(iq.size())/rate
                 <<",\"realTimeFactor\":"<<seconds/(double(iq.size())/rate)<<"}\n";
        return 0;
    }
    size_t pos=0,block=0;
    const size_t chunks[]={1,113,8191,4096,997,20};
    WenetPacket packet{};
    std::vector<std::array<uint8_t,256>> expected;
    while(pos<iq.size()) {
        const size_t count=std::min(chunks[block++%6],iq.size()-pos);
        modem.push(iq.data()+pos,count,pos);pos+=count;
        while(modem.pop(packet)) {
            assert(packet.throughSample<=pos && packet.throughSample>0);
            output.write(reinterpret_cast<char*>(packet.bytes.data()),256);expected.push_back(packet.bytes);
        }
    }
    modem.finish(); const auto stats=modem.stats(); modem.finish();
    assert(modem.stats().packets==stats.packets && modem.stats().finished && !modem.stats().locked);
    modem.push(iq.data(),iq.size(),0); assert(modem.stats().packets==stats.packets);
    // Reset at a discontinuity, then replay the same vector at a new source clock.
    WenetModem fresh({profile,rate,tune,double(rate)});
    fresh.push(iq.data(),std::min(iq.size(),size_t(31000)),0);
    fresh.gap(1234567); assert(!fresh.pop(packet));
    pos=0;size_t index=0;
    while(pos<iq.size()) {
        size_t count=std::min(size_t(2048),iq.size()-pos);
        fresh.push(iq.data()+pos,count,pos+1234567);pos+=count;
        while(fresh.pop(packet)) {assert(index<expected.size() && packet.bytes==expected[index++]);}
    }
    assert(index==expected.size());fresh.cancel();assert(!fresh.pop(packet) && !fresh.stats().finished);
    // One oversized caller block intentionally overruns the bounded output mailbox.
    WenetModem overflow({profile,rate,tune,double(rate)});
    overflow.push(iq.data(),iq.size(),0);size_t queued=0;
    while(overflow.pop(packet)) ++queued;
    assert(queued<=16 && queued+overflow.stats().outputDrops==overflow.stats().packets);
    overflow.cancel();assert(!overflow.pop(packet));
    std::cout<<"{\"packets\":"<<stats.packets<<",\"candidates\":"<<stats.candidates
             <<",\"fecFailures\":"<<stats.fecFailures<<",\"parityUnconverged\":"<<stats.parityUnconverged<<",\"crcFailures\":"<<stats.crcFailures
             <<",\"correctedBits\":"<<stats.correctedBits<<",\"offsetHz\":"<<stats.offsetEstimateHz
             <<",\"ebNoEstimateDb\":"<<stats.ebNoEstimateDb<<",\"queueDropsTest\":"<<overflow.stats().outputDrops<<"}\n";
}
