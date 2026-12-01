#include "app/src/main/cpp/consumers/vfo_consumer.h"
#include "app/src/main/cpp/consumers/spectrum_consumer.h"
#include "app/src/main/cpp/pool/iq_pool.h"
#include "native/common/input_rates.h"
#include <cassert>
#include <chrono>
#include <iostream>
#include <thread>
using namespace sdr;
using namespace std::chrono_literals;

void qualify(unsigned rate) {
    constexpr int64_t center=100000000;
    const auto width=std::min(4032u,input_rates::blockLimit(rate));
    auto bounds=IqPool::Config::forDepth(rate,width,150ms);
    assert(uint64_t(bounds.retainedBlocks)*width*1000>=uint64_t(rate)*150);
    IqPool pool(bounds);
    auto vfo=std::make_shared<VfoConsumer>(center,0,VfoSettings{VfoMode::Nfm,0,12500,false,-120},8,rate);
    auto fft=std::make_shared<SpectrumConsumer>();
    auto a=pool.attach(vfo), b=pool.attach(fft);
    constexpr double tau=6.283185307179586;
    std::vector<cf32> samples(width);
    VfoPcmBlock pcm; SpectrumFrame spectrum; uint64_t tick=0;
    bool got=false;
    for(unsigned block=0;block<12;++block) {
        for(unsigned i=0;i<width;++i) samples[i]=std::polar(.5f,float(tau*(tick+i)*64/FFT_SIZE));
        assert(pool.pushCf32(reinterpret_cast<const uint8_t*>(samples.data()),width*sizeof(cf32),width,{tick,rate,center,0,false})==IqPool::Push::Published);
        auto deadline=std::chrono::steady_clock::now()+2s;
        while (!vfo->read(0,1,pcm)) {
            assert(std::chrono::steady_clock::now()<deadline);
            std::this_thread::yield();
        }
        assert(pcm.count && pcm.count<=pcm.raw.size());
        if(fft->readLatest(0,0,spectrum)) got=true;
        tick+=width;
    }
    assert(got && spectrum.sampleRate==rate && spectrum.centerHz==center);
    const auto bin=std::max_element(spectrum.dbfs.begin(),spectrum.dbfs.end())-spectrum.dbfs.begin();
    assert(bin==FFT_SIZE/2+64);
    const auto pcmStats = vfo->stats();
    const auto fftStats = fft->stats();
    const auto producer = pool.producerStats();
    assert(producer && !producer->droppedIncomingBlocks);
    assert(!pcmStats.poolSkippedBlocks && !pcmStats.outputDroppedBlocks &&
           !pcmStats.unsupportedRateBlocks && !pcmStats.outOfSpanBlocks);
    assert(!fftStats.poolSkippedBlocks && !fftStats.publicationBusy);
    assert(pool.detach(a.handle,2s)==IqPool::Completion::Complete && pool.detach(b.handle,2s)==IqPool::Completion::Complete);
    std::cout<<"PASS POOL/SPECTRUM/VFO "<<rate<<" block="<<width<<" slots="<<bounds.slots<<" retained="<<bounds.retainedBlocks<<" depth_ms="<<1000.*bounds.retainedBlocks*width/rate<<" bytes_IQ="<<uint64_t(bounds.slots)*width*sizeof(cf32)<<" FFT_peak="<<bin<<" drops=0\n";
}
int main() {
#define SDR_INPUT_RATE(hz, raw, pooled) qualify(hz);
#include "native/common/input_rates.def"
#undef SDR_INPUT_RATE
    qualify(3000000); // Unlisted, converter-feasible acquisition.
}
