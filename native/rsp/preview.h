// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once
#include <array>
#include <complex>
#include <cmath>
#include <cstdint>
#include <algorithm>
#include <stdexcept>
namespace zare::rsp {
constexpr double pi = 3.14159265358979323846;
template<int N, int D, class T> struct Decimator {
    std::array<float,N> taps{}; std::array<T,N> delay{}; int at=0, phase=0;
    explicit Decimator(double cutoff) {
        double sum=0;
        for(int i=0;i<N;++i){double x=i-(N-1)/2.;double h=x==0?2*cutoff:std::sin(2*pi*cutoff*x)/(pi*x);
            taps[i]=float(h*(0.54-0.46*std::cos(2*pi*i/(N-1))));sum+=taps[i];}
        for(auto& t:taps)t=float(t/sum);
    }
    void reset(){delay.fill(T{});at=phase=0;}
    bool push(T value,T& result){delay[at]=value;at=(at+1)%N;if(++phase<D)return false;phase=0;result=T{};
        int j=at;for(int i=0;i<N;++i){if(--j<0)j=N-1;result+=delay[j]*taps[i];}return true;}
};
// Raw CS16 -> float, 2 MHz -> 250 kHz complex -> mono FM -> 50 kHz PCM.
// No CU8 narrowing; Android output alone resamples the 50 kHz playback stream.
class Preview {
    Decimator<161,8,std::complex<float>> channel{100000./2000000};
    Decimator<129,5,float> audio{15000./250000};
    std::complex<float> previous{}; bool havePrevious=false; float deemphasis=0;
    std::array<std::complex<float>,1024> ring{}; unsigned ringAt=0, spectrumClock=0;
public:
    std::array<float,1024> spectrum{};
    Preview(){spectrum.fill(-140);}
    void reset(){channel.reset();audio.reset();previous={};havePrevious=false;deemphasis=0;ring.fill({});ringAt=spectrumClock=0;spectrum.fill(-140);}
    int process(const uint8_t* bytes,int count,float* pcm,int capacity){
        if(count<0||count>16128||count%4||capacity<(count/4+39)/40)throw std::invalid_argument("Invalid CS16 preview buffers");
        int produced=0;
        for(int i=0;i<count;i+=4){auto word=[&](int p){int v=int(bytes[p])|(int(bytes[p+1])<<8);return float(v>=32768?v-65536:v)/32768.f;};
            std::complex<float> x{word(i),word(i+2)};ring[ringAt]=x;ringAt=(ringAt+1)%1024;
            if(++spectrumClock>=200000){spectrumClock=0;fft();}
            std::complex<float> y;if(!channel.push(x,y))continue;
            float demod=0;if(havePrevious){auto z=y*std::conj(previous);demod=std::atan2(z.imag(),z.real())*float(250000/(2*pi*75000));}
            previous=y;havePrevious=true;float filtered;if(!audio.push(demod,filtered))continue;
            // 50 us Europe FM deemphasis. Fixed modest playback gain, no AGC/stereo/RDS.
            deemphasis+=float(1-std::exp(-1./(50000*50e-6)))*(filtered-deemphasis);
            pcm[produced++]=std::clamp(deemphasis*0.4f,-1.f,1.f);
        }return produced;
    }
private:
    void fft(){auto a=ring;double sum=0;
        for(unsigned i=0;i<1024;++i){float w=float(.5-.5*std::cos(2*pi*i/1023));a[i]=ring[(ringAt+i)%1024]*w;sum+=w;}
        for(unsigned i=1,j=0;i<1024;++i){unsigned bit=512;for(;j&bit;bit>>=1)j^=bit;j^=bit;if(i<j)std::swap(a[i],a[j]);}
        for(unsigned len=2;len<=1024;len*=2){auto step=std::polar(1.f,float(-2*pi/len));for(unsigned i=0;i<1024;i+=len){std::complex<float>w{1,0};for(unsigned j=0;j<len/2;++j){auto u=a[i+j],v=a[i+j+len/2]*w;a[i+j]=u+v;a[i+j+len/2]=u-v;w*=step;}}}
        for(unsigned i=0;i<1024;++i)spectrum[(i+512)%1024]=float(10*std::log10(std::max(1e-14,double(std::norm(a[i]))/(sum*sum))));
    }
};
}
