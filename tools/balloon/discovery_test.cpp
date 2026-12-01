// SPDX-License-Identifier: GPL-3.0-or-later
#include "../../native/balloon/discovery.h"
#include <cassert>
#include <iostream>
using namespace sdr::balloon;
int main() {
    WenetConfig c{WenetProfile::Auto,2048000,0,2048000};
    Discovery d(c);assert(d.eligibleMask()==7 && d.activeMask()==7 && d.selected()==-1);
    for(int p=0;p<3;++p) {
        d.reset();assert(d.verified(p,100));assert(d.selected()==p && d.activeMask()==(1u<<p));
        assert(!d.verified((p+1)%3,101)); // loser cannot publish or refresh
        assert(!d.advance(100+120ULL*c.inputRate-1));
        for(int n=0;n<100;++n)assert(!d.advance(100)); // replay pause: no input time
        assert(d.advance(100+120ULL*c.inputRate));assert(d.selected()==-1);
    }
    assert(d.winner({99,99,99})==0);assert(d.winner({100,99,99})==1);
    assert(d.winner({UINT64_MAX,UINT64_MAX,UINT64_MAX})==-1);
    assert(d.verified(2,500));assert(!d.verified(2,499));
    assert(d.deadline()==500+120ULL*c.inputRate);d.reset();assert(!d.verifiedLock());
    for(int p=0;p<3;++p) {
        c.profile=static_cast<WenetProfile>(p);Discovery explicitMode(c);
        assert(explicitMode.activeMask()==(1u<<p));assert(explicitMode.verified(p,10));
        assert(!explicitMode.advance(1000000000));assert(explicitMode.selected()==p);
    }
    c.profile=WenetProfile::Auto;c.inputRate=1024000;c.usableBandwidthHz=1024000;
    assert(Discovery(c).eligibleMask()==6);
    c.inputRate=256000;c.usableBandwidthHz=256000;assert(Discovery(c).eligibleMask()==4);
    c.inputRate=2000000;c.usableBandwidthHz=300000;assert(Discovery(c).eligibleMask()==4);
    c.usableBandwidthHz=500000;c.offsetHz=100000;assert(Discovery(c).eligibleMask()==4);
    c.offsetHz=249000;bool rejected=false;try {Discovery noInput(c);}catch(const std::invalid_argument&){rejected=true;}assert(rejected);
    std::cout<<"PASS discovery: 3 acquisitions; loser/stale refusal; deterministic ties; 120 input seconds; pause/short input; explicit mode; rate/bandwidth/offset eligibility\n";
}
