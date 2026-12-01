// SPDX-License-Identifier: GPL-3.0-or-later
// Phase-search decision method adapted from AIS-catcher PhaseSearchEMA,
// Copyright (c) 2021-2026 jvde.github@gmail.com, GPL-3.0-or-later.
// See licenses/AIS_MSK_RECOVERY.txt for the exact source and attribution.
#pragma once
#include <array>
#include <algorithm>
#include <complex>
#include <cmath>
#include <cstdint>

namespace sdr::ais_detail {
constexpr int kRecoveredPerChannel=4;
constexpr int kRecoveredRecordBytes=146;
constexpr int kRecoveryTransferBytes=2+2*kRecoveredPerChannel*kRecoveredRecordBytes;
struct RecoveredFrame {
    std::array<uint8_t,128> wire{};
    int length=0;
    int64_t observed=0,signalTwice=0;
    double score=0;
};

// Bounded, allocation-free burst recovery. It sees the same normalized channel
// samples for every input format; no CRC-directed bit changes are made.
class MskRecovery {
    using Complex=std::complex<double>;
    static constexpr int kRing=8192;
    static constexpr double pi=3.14159265358979323846;
    std::array<Complex,kRing> ring_{},work_{},filtered_{};
    int64_t origin_=0,lastTick_=0;
    std::array<double,13> gaussian_{};
    std::array<Complex,16> axes_{};
    int64_t total_=0,start_=-1;
    int quiet_=0;
    double noise_=0,power_=0,delay_=0;

    struct Hdlc {
        std::array<uint8_t,1250> bits{};
        uint32_t recent=0;
        int size=0,ones=0;
        bool collecting=false;
        std::array<uint8_t,128> wire{};
        int length=0;
        bool bit(bool value) {
            recent=(recent<<1)|value;
            if(collecting){if(size==int(bits.size())){collecting=false;size=0;}else bits[size++]=value;}
            if((recent&255)==126){
                bool valid=false;
                if(collecting&&size>8)valid=decode(size-8);
                const auto prefix=(recent>>8)&65535;
                collecting=std::min(__builtin_popcount(prefix^0x5555u),__builtin_popcount(prefix^0xaaaau))<=4;
                size=ones=0;
                return valid;
            }
            ones=value?ones+1:0;
            if(ones>=7){collecting=false;size=0;}
            return false;
        }
        bool decode(int end) {
            wire.fill(0);int count=0,run=0;
            for(int i=0;i<end;++i){bool value=bits[i];if(run==5){if(value)return false;run=0;continue;}
                if(count==1024)return false;
                if(value)wire[count/8]|=1<<(count%8);
                ++count;run=value?run+1:0;
            }
            if(count%8||run==5||count<56)return false;
            length=count/8;uint16_t crc=0xffff;
            for(int n=0;n<length;++n){crc^=wire[n];for(int j=0;j<8;++j)crc=(crc&1)?(crc>>1)^0x8408:crc>>1;}
            const int type=wire[0]>>2;
            const uint32_t mmsi=(uint32_t(wire[1])<<22)|(uint32_t(wire[2])<<14)|(uint32_t(wire[3])<<6)|(wire[4]>>2);
            return crc==0xf0b8&&type>=1&&type<=27&&mmsi>0&&mmsi<=999999999;
        }
    };
    struct OrdinaryClock {
        double phase=0;bool previous=false,ready=false;int64_t flag=-1;Hdlc h;
    };
    std::array<OrdinaryClock,8> ordinary_{};
    bool lastLevel_=false;
    int64_t ordinaryValid_=-1,ordinaryStart_=-1;
    void candidate(const Hdlc& h,double time,double score,int64_t observed) {
        const auto whole=int64_t(std::floor(time));
        if(whole<start_||whole+1>=total_)return;
        // Level ordinal zero is the second 32 kHz channel output. Restore
        // its ideal source grid before subtracting fixed converter/FIR delay;
        // do not interpolate rounded scheduler ticks for rational input rates.
        const double relative=(time+2)*sourceRate_/32000.0-1-delay_;
        const int64_t stamp=2*origin_+int64_t(std::llround(relative*2));
        if(stamp<0)return;
        // A burst can contain adjacent messages. Competing phase hypotheses of
        // the same closing flag compete by signal coherence, never CRC repair.
        int slot=count;
        for(int n=0;n<count;++n)
            if(std::llabs(frames[n].signalTwice-stamp)<=int64_t(2*sourceRate_/1000)) {slot=n;break;}
        if(slot==count){if(count==kRecoveredPerChannel){overflow=true;return;}++count;}
        else if(score<=frames[slot].score)return;
        auto& out=frames[slot];out.wire=h.wire;out.length=h.length;
        out.observed=observed;out.signalTwice=stamp;out.score=score;
    }
    int sourceRate_=0;
    void recover(int64_t observed) {
        const int length=int(total_-start_);
        if(start_<0||length<150||length>=kRing)return;
        // The same ordinary decisions are delivered to Kotlin. A verified closing
        // flag near this burst's end makes the expensive recovery unnecessary.
        // Bypass only when one verified ordinary frame covers the burst,
        // including its preamble. A good final frame must not hide an earlier
        // weak frame in a contiguous multi-slot transmission.
        if(ordinaryStart_>=start_ && ordinaryStart_-start_<=200 &&
           ordinaryValid_>=start_ && total_-ordinaryValid_<=128)return;
        constexpr double period=32000.0/9600;
        for(int frequency=-1800;frequency<=1800;frequency+=50) {
            const auto step=std::polar(1.0,-2*pi*frequency/32000);
            Complex oscillator{1,0};
            for(int n=0;n<length;++n){work_[n]=ring_[(start_+n)%kRing]*oscillator;oscillator*=step;}
            // Finite boundary windows use only real samples and are normalized.
            // There is no appended PCM/IQ or extrapolated source clock at EOF.
            for(int n=0;n<length;++n){Complex sum{};double weight=0;
                for(int tap=-6;tap<=6;++tap)if(n+tap>=0&&n+tap<length){sum+=work_[n+tap]*gaussian_[tap+6];weight+=gaussian_[tap+6];}
                filtered_[n]=sum/weight;
            }
            for(int phase=0;phase<16;++phase) {
                std::array<double,16> quality{};
                std::array<uint8_t,16> signs{};
                int best=0,rotation=0;bool ready=false,previous=false;
                double projection=0,energy=0;Hdlc h;
                for(double position=8+phase*period/16;position+1<length;position+=period) {
                    const int index=int(position);const double fraction=position-index;
                    Complex value=filtered_[index]*(1-fraction)+filtered_[index+1]*fraction;
                    switch(rotation++&3){case 1:value*=Complex{0,1};break;case 2:value=-value;break;case 3:value*=Complex{0,-1};break;}
                    for(int k=0;k<16;++k){const double t=value.real()*axes_[k].real()+value.imag()*axes_[k].imag();
                        signs[k]=uint8_t((signs[k]<<1)|(t>0));quality[k]=.85*quality[k]+.15*std::abs(t);}
                    int next=best;double maximum=-1;
                    for(int d=-1;d<=1;++d){const int k=(best+d+16)&15;if(quality[k]>maximum){maximum=quality[k];next=k;}}
                    best=next;
                    projection+=std::abs(value.real()*axes_[best].real()+value.imag()*axes_[best].imag());energy+=std::abs(value);
                    const bool level=((signs[best]>>3)^(signs[best]>>4))&1;
                    if(ready&&h.bit(level==previous))
                        candidate(h,start_+position-3*period,projection/std::max(energy,1e-30),observed);
                    previous=level;ready=true;
                }
            }
        }
    }
public:
    std::array<RecoveredFrame,kRecoveredPerChannel> frames{};
    int count=0;
    bool overflow=false;
    MskRecovery(){
        for(int n=0;n<8;++n)ordinary_[n].phase=n/8.0;
        for(int k=0;k<16;++k)axes_[k]=std::polar(1.0,(k+.5)*pi/16);
        for(int k=-6;k<=6;++k)gaussian_[k+6]=std::exp(-.5*k*k/(1.1*1.1));
    }
    void configure(int rate,double fixedDelay){sourceRate_=rate;delay_=fixedDelay;}
    void beginBlock(){count=0;overflow=false;}
    void reset(){
        total_=0;start_=-1;quiet_=0;noise_=0;power_=0;ordinaryValid_=ordinaryStart_=-1;lastLevel_=false;
        ordinary_={};for(int n=0;n<8;++n)ordinary_[n].phase=n/8.0;
        beginBlock();
    }
    void hint(bool level){
        const bool transition=level!=lastLevel_;lastLevel_=level;
        for(auto& clock:ordinary_){
            if(transition){const double error=clock.phase>.5?clock.phase-1:clock.phase;clock.phase-=error*.10;}
            const double before=clock.phase;clock.phase+=.3;
            if(before<.5&&clock.phase>=.5){
                if(clock.ready){
                    if(clock.h.bit(level==clock.previous)){ordinaryValid_=total_;ordinaryStart_=clock.flag;}
                    if((clock.h.recent&255)==126)clock.flag=total_;
                }
                clock.previous=level;clock.ready=true;
            }
            if(clock.phase>=1)clock.phase-=1;
        }
    }
    void push(double real,double imag,int64_t sourceTick){
        if(total_==0)origin_=sourceTick-(2LL*sourceRate_/32000-1);
        lastTick_=sourceTick;
        ring_[total_%kRing]={real,imag};++total_;
        const double p=real*real+imag*imag;
        power_+=(p-power_)/16;
        // Let the reset FIR transient settle before declaring an energy onset.
        // The ordinary modem still receives every sample during these 2 ms.
        if(total_<=64){noise_=power_;return;}
        // Avoid a near-zero first FIR transient pinning the noise estimate.
        // This relative bootstrap has no input-format quantization floor.
        noise_=std::max(noise_,power_/10);
        if(noise_<=0)noise_=p;
        else noise_+=(std::min(p,4*noise_)-noise_)/1600;
        if(power_>(start_<0?2.5:1.5)*noise_){if(start_<0)start_=std::max<int64_t>(0,total_-1-48);quiet_=0;}
        else if(start_>=0&&++quiet_>=32){recover(sourceTick);start_=-1;}
        // Longer than a maximum AIS message, including bit stuffing/guard time.
        // Abandon a carrier/interferer candidate; the ordinary modem continues.
        if(start_>=0&&total_-start_>=kRing-32)start_=-1;
    }
    void finish(){if(start_>=0&&total_){recover(lastTick_);start_=-1;}}
};

// Fixed transfer layout, little endian, owned bytes. Prefix: record count and
// overflow flag. Record: channel, length, observed, signalTwice, 128 wire bytes.
template<class Channels> void encodeRecovery(const Channels& channels,uint8_t* out) {
    out[0]=out[1]=0;
    for(int c=0;c<2;++c){const auto& recovery=channels[c].recovery;
        if(recovery.overflow)out[1]=1;
        for(int n=0;n<recovery.count;++n){const auto& frame=recovery.frames[n];
            auto* record=out+2+(out[0]++)*kRecoveredRecordBytes;
            record[0]=uint8_t(c);record[1]=uint8_t(frame.length);
            for(int b=0;b<8;++b){record[2+b]=uint64_t(frame.observed)>>(8*b);record[10+b]=uint64_t(frame.signalTwice)>>(8*b);}
            std::copy_n(frame.wire.begin(),128,record+18);
        }
    }
}
} // namespace sdr::ais_detail
