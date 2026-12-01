// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once
#include "../common/complex_rate_converter.h"
#include "modem_types.h"
#include <algorithm>
#include <array>
#include <cmath>
#include <numeric>
#include <stdexcept>
namespace sdr::balloon {
inline bool eligible(WenetConfig c, int profile) {
    if(profile<0 || profile>2 || !c.inputRate || c.inputRate>sdr::rate_conversion::maxClock ||
       !std::isfinite(c.offsetHz) || !std::isfinite(c.usableBandwidthHz) || c.usableBandwidthHz<=0) return false;
    const uint32_t rate=profile==0?1152000:profile==1?960000:48000;
    const double pass=profile==0?210000:profile==1?175000:8000;
    return rate_conversion::feasible(c.inputRate,rate,profile==2?1023:127) &&
        std::abs(c.offsetHz)+pass<=std::min(double(c.inputRate),c.usableBandwidthHz)/2;
}
// Worker-owned, sample-clock-only protocol selection. No sync/carrier API exists.
class Discovery {
public:
    explicit Discovery(WenetConfig c):automatic_(c.profile==WenetProfile::Auto),rate_(c.inputRate),explicit_(int(c.profile)) {
        for(int p=0;p<3;++p) if(eligible(c,p) && (automatic_ || p==explicit_)) mask_|=1u<<p;
        if(!mask_) throw std::invalid_argument("No eligible Balloon protocol at this rate/bandwidth/offset");
        reset();
    }
    void reset() {selected_=automatic_?-1:explicit_;havePacket_=false;last_=0;}
    uint32_t eligibleMask() const {return mask_;}
    uint32_t activeMask() const {return selected_<0?mask_:(1u<<selected_);}
    int selected() const {return selected_;}
    int winner(const std::array<uint64_t,3>& firstVerified) const {
        int best=-1;uint64_t first=UINT64_MAX;
        for(int p=0;p<3;++p)if((activeMask()&(1u<<p)) && firstVerified[p]<first) {
            best=p;first=firstVerified[p];
        }
        return best;
    }
    bool verifiedLock() const {return havePacket_;}
    uint64_t deadline() const {return automatic_ && havePacket_?last_+uint64_t(rate_)*120:UINT64_MAX;}
    bool advance(uint64_t through) {
        if(through<deadline()) return false;
        reset();return true;
    }
    // Call only for outputs already accepted by modem framing/FEC/CRC gates.
    bool verified(int profile,uint64_t through) {
        if(profile<0 || profile>2 || !(activeMask()&(1u<<profile)))return false;
        if(havePacket_ && through<last_)return false;
        selected_=profile;havePacket_=true;last_=through;return true;
    }
private:
    bool automatic_;uint32_t rate_,mask_=0;int explicit_,selected_=-1;bool havePacket_=false;uint64_t last_=0;
};
}
