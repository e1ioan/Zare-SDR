// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once
#include <array>
#include <algorithm>
#include <cmath>
#include <cstdint>
namespace zare {
// Owned implementation of sync-trained sampling. See DMR_MATCHED_RESEARCH.md.
// No second decoder, output device, source clock or per-sample allocation.
// Analytic RRC:48k samples/s,4800symbols/s, alpha0.2,7-symbol span.
// Symmetric71 taps, unity DC gain;35-sample delay.
class DmrMatchedRrc {
    std::array<float,71> history{};
public:
    int16_t push(int16_t sample) {
        static constexpr float taps[] = {
            -0.0379343591261f, -0.0498223858873f, -0.0569413908602f, -0.0577750618249f, -0.0514128374151f,
            -0.0377312525067f, -0.0174985561225f, 0.0076172471643f, 0.035147088427f, 0.0620248049303f,
            0.0848826363157f, 0.100412879176f, 0.105760784178f, 0.0989075144688f, 0.0789999117642f,
            0.0465864194112f, 0.00372576904611f, -0.0460535951864f, -0.0979509332604f, -0.146238937172f,
            -0.18473313958f, -0.207346017499f, -0.208675816408f, -0.184573816019f, -0.132633001783f,
            -0.052546192118f, 0.0537077188322f, 0.181875526732f, 0.325647224464f, 0.477067226856f,
            0.627108156507f, 0.766359502196f, 0.8857712693f, 0.977386209483f, 1.03499409692f,
            1.05464790895f, 1.03499409692f, 0.977386209483f, 0.8857712693f, 0.766359502196f,
            0.627108156507f, 0.477067226856f, 0.325647224464f, 0.181875526732f, 0.0537077188322f,
            -0.052546192118f, -0.132633001783f, -0.184573816019f, -0.208675816408f, -0.207346017499f,
            -0.18473313958f, -0.146238937172f, -0.0979509332604f, -0.0460535951864f, 0.00372576904611f,
            0.0465864194112f, 0.0789999117642f, 0.0989075144688f, 0.105760784178f, 0.100412879176f,
            0.0848826363157f, 0.0620248049303f, 0.035147088427f, 0.0076172471643f, -0.0174985561225f,
            -0.0377312525067f, -0.0514128374151f, -0.0577750618249f, -0.0569413908602f, -0.0498223858873f,
            -0.0379343591261f
        };
        for(unsigned i=0;i<70;++i)history[i]=history[i+1];
        history[70]=sample;float sum=0;
        for(unsigned i=0;i<71;++i)sum+=taps[i]*history[i];
        return int16_t(std::clamp(sum/9.82287729576f,-32768.0f,32767.0f));
    }
};
class DmrSymbolSync {
    std::array<int16_t,1024> history{};
    unsigned next=0, count=0;
    double phase=4.5;
    bool locked=false;
public:
    struct Fit { int shift, center, outerHigh, outerLow, upper, lower; double phase; };
    void reset() { next=0; count=0; phase=4.5; locked=false; }
    void push(int16_t sample) {
        history[next]=sample; next=(next+1)%history.size();
        if(count<history.size())++count;
    }
    bool trained() const { return locked; }
    // Delay from the latest real filtered input; caller bounds lookback < count.
    double sample(double delay) const {
        const unsigned k=unsigned(delay); const double f=delay-k;
        return history[(next+history.size()-1-k)%history.size()]*(1-f)+
               history[(next+history.size()-2-k)%history.size()]*f;
    }
    int symbol() const { return int(std::lround(sample(9-phase))); }
    bool fit(const unsigned char* pattern, int length, Fit& fit) {
        if(!pattern || length!=24 || count<910)return false;
        int balance=0;
        for(int i=0;i<24;++i) {
            if(pattern[i]!=1 && pattern[i]!=3)return false;
            balance+=pattern[i]==1?1:-1;
        }
        if(balance!=0)return false; // DMR BS voice/data syncs are balanced.
        double best=1e30, bestPhase=4.5, center=0, amplitude=0;
        // Fixed 33 candidates; at most 24 interpolations per candidate.
        for(int step=0;step<=32;++step) {
            const double p=.5+step*.25;
            double mean=0, amp=0;std::array<double,24> values{};
            for(int i=0;i<24;++i) {
                values[i]=sample(9-p+(23-i)*10);
                mean+=values[i];amp+=values[i]*(pattern[i]==1?1:-1);
            }
            mean/=24; amp/=24;
            if(amp<256)continue;
            double error=0;
            for(int i=0;i<24;++i) {
                const double e=values[i]-mean-amp*(pattern[i]==1?1:-1);
                error+=e*e;
            }
            error/=24*amp*amp;
            if(error<best) { best=error;bestPhase=p;center=mean;amplitude=amp; }
        }
        if(best>.16)return false; // Failed fit leaves existing sampler unchanged.
        fit={int(std::lround(bestPhase-4.5)),int(std::lround(center)),
             int(std::lround(center+amplitude)),int(std::lround(center-amplitude)),
             int(std::lround(center+amplitude*2/3)),int(std::lround(center-amplitude*2/3)),bestPhase};
        // Caller shifts the *next symbol's* schedule by this integer, keeping
        // the fractional point near its center. No input is skipped or padded.
        phase=bestPhase-fit.shift;locked=true;return true;
    }
};
}
