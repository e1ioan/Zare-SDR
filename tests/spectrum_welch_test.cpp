#include "../app/src/main/cpp/spectrum.h"
#include "spectrum_0367_reference.h"
#include <cassert>
#include <chrono>
#include <iostream>
#include <random>
#include <thread>
#include <vector>
using Bins = std::array<float, sdr::FFT_SIZE>;
static std::vector<uint8_t> tone(int count, double bin, double amplitude=70) {
    std::vector<uint8_t> iq(2*count);
    for(int i=0;i<count;++i) {
        double phase=2*3.14159265358979323846*bin*i/sdr::FFT_SIZE;
        iq[2*i]=uint8_t(std::round(127.5+amplitude*std::cos(phase)));
        iq[2*i+1]=uint8_t(std::round(127.5+amplitude*std::sin(phase)));
    }
    return iq;
}
static void reference(const std::vector<uint8_t>& iq, Bins& db) {
    int count=iq.size()/2, windows=1+(count-sdr::FFT_SIZE+1023)/1024;
    std::array<double,sdr::FFT_SIZE> power{};
    Bins one{};
    for(int w=0;w<windows;++w) {
        int start=windows==1?0:w*(count-sdr::FFT_SIZE)/(windows-1);
        reference0367::spectrum(iq.data()+2*start,one.data());
        for(int b=0;b<sdr::FFT_SIZE;++b) power[b]+=std::pow(10.0,one[b]/10.0);
    }
    for(int b=0;b<sdr::FFT_SIZE;++b)db[b]=float(10*std::log10(power[b]/windows));
}
int main() {
    Bins bins{}, expected{};
    for(int count: {2048,2049,3000,4096,16384,32768}) {
        auto iq=tone(count,-256);
        double effective=sdr::welchSpectrum(iq.data(),count,bins.data());
        assert(effective>=1 && effective<=1+(count-2048+1023)/1024);
        assert(std::max_element(bins.begin(),bins.end())-bins.begin()==768);
        assert(std::abs(bins[768]-20*std::log10(70.0/127.5))<0.03);
        reference(iq,expected);
        for(int b=0;b<2048;++b)assert(std::abs(expected[b]-bins[b])<0.002);
    }
    auto iq=tone(16384,256.35); reference(iq,expected);
    sdr::welchSpectrum(iq.data(),16384,bins.data());
    for(int b=0;b<2048;++b) assert(std::abs(expected[b]-bins[b])<0.002);
    // A signal in the start of a block is absent from the old tail-only display.
    iq=tone(16384,180); std::fill(iq.begin()+8192,iq.end(),128);
    sdr::welchSpectrum(iq.data(),16384,bins.data());
    reference0367::spectrum(iq.data()+iq.size()-4096,expected.data());
    assert(bins[1204]>-20 && expected[1204]<-130);
    // The end of a non-hop-aligned block contributes; never pad/drop the tail.
    iq.assign(2*3000,128); auto tail=tone(952,400);
    std::copy(tail.begin(),tail.end(),iq.end()-tail.size());
    sdr::welchSpectrum(iq.data(),3000,bins.data()); assert(bins[1424]>-25);
    iq.assign(32768,128);sdr::welchSpectrum(iq.data(),16384,bins.data());
    for(float v:bins) assert(v<=-139.9f && std::isfinite(v));
    // Seeded complex white noise: average power and reduced variance, no RF claim.
    std::mt19937 random(20261104);std::normal_distribution<double> gaussian(0,8);
    double sum=0,sum2=0,oldSum=0,oldSum2=0,medianRatio=0;
    int observations=0;
    for(int frame=0;frame<40;++frame) {
        for(auto& sample:iq)sample=uint8_t(std::clamp(std::round(127.5+gaussian(random)),0.0,255.0));
        double effective=sdr::welchSpectrum(iq.data(),16384,bins.data());
        assert(effective>14.2 && effective<14.3);
        reference0367::spectrum(iq.data()+iq.size()-4096,expected.data());
        double frameMean=0;std::vector<double> values;
        for(int b=8;b<2040;++b) {
            if(std::abs(b-1024)<8)continue;
            double p=std::pow(10.0,bins[b]/10.0),old=std::pow(10.0,expected[b]/10.0);
            sum+=p;sum2+=p*p;oldSum+=old;oldSum2+=old*old;observations++;
            frameMean+=p;values.push_back(p);
        }
        std::sort(values.begin(),values.end());medianRatio+=values[values.size()/2]/(frameMean/values.size());
    }
    double mean=sum/observations,oldMean=oldSum/observations;
    double variance=sum2/observations/(mean*mean)-1,oldVariance=oldSum2/observations/(oldMean*oldMean)-1;
    double energy=0,coherent=0;
    for(double w:sdr::spectrumPlan().window) {energy+=w*w;coherent+=w;}
    double theory=2*std::pow(8.0/127.5,2)*energy/(coherent*coherent);
    assert(std::abs(mean/theory-1)<0.025);assert(std::abs(mean/oldMean-1)<0.025);
    assert(variance<0.09 && oldVariance>0.9);assert(medianRatio/40>0.965 && medianRatio/40<0.99);
    std::cout<<"Noise mean/theory="<<mean/theory<<" relative variance old/new="<<oldVariance<<"/"<<variance<<" median/mean="<<medianRatio/40<<"\n";
    // Plan sharing must not mix concurrent invocation scratch or history.
    std::vector<std::thread> threads;
    for(int t=0;t<4;++t)threads.emplace_back([t]{
        auto data=tone(16384,200+t*80);Bins local{};
        for(int n=0;n<20;++n){sdr::welchSpectrum(data.data(),16384,local.data());assert(std::max_element(local.begin(),local.end())-local.begin()==1224+t*80);}
    });
    for(auto& worker:threads)worker.join();
    double total=0,max=0;const int runs=250;
    for(int n=0;n<runs;++n){
        auto start=std::chrono::steady_clock::now();sdr::welchSpectrum(iq.data(),16384,bins.data());
        double ms=std::chrono::duration<double,std::milli>(std::chrono::steady_clock::now()-start).count();total+=ms;max=std::max(max,ms);
    }
    std::cout<<"Host warm 15-window frame avg/max="<<total/runs<<"/"<<max<<"ms; display interval=50ms. Not phone timing.\n";
    std::cout<<"PASS Welch: tone amplitude/bin/scalloping, reference power average, whole-block coverage, DC, white-noise power/variance, variable blocks and concurrent isolation\n";
}
