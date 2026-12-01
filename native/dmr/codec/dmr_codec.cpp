// SPDX-License-Identifier: GPL-3.0-or-later
#include "dmr_codec.h"
#include <algorithm>
#include <cmath>
#include <cstring>
#include <stdexcept>
extern "C" {
#include "mbelib.h"
void mbe_setRandomState(unsigned int* state);
}

namespace zare {
namespace {
void clearBytes(void* storage,size_t size) {
    auto* bytes=static_cast<volatile uint8_t*>(storage);
    while (size--) *bytes++=0;
}
}
struct DmrCodec::State {
    mbe_parms cur{}, prev{}, enhanced{};
    unsigned random=1;
};

DmrCodec::DmrCodec() : state(std::make_unique<State>()) { reset(); }
DmrCodec::~DmrCodec() { clearBytes(state.get(),sizeof(State)); }
void DmrCodec::reset() {
    state->random=1;
    mbe_initMbeParms(&state->cur,&state->prev,&state->enhanced);
}
speech::Result DmrCodec::decode(const speech::Unit& unit) {
    if (unit.profile!=speech::Profile::DmrAmbe2450 ||
        unit.quality.first>3 || unit.quality.total<unit.quality.first ||
        unit.quality.total-unit.quality.first>3 || (unit.bits[6]&0x7f) ||
        std::any_of(unit.bits.begin()+7,unit.bits.end(),[](uint8_t b){return b!=0;}))
        throw std::invalid_argument("Invalid DMR codec speech unit");
    char bits[49]{}, error[64]{};
    if (unit.quality.erasure) {
        if (std::any_of(unit.bits.begin(),unit.bits.end(),[](uint8_t b){return b!=0;}))
            throw std::invalid_argument("DMR erasure must carry zero bits");
        // The reference decoder's explicit erasure (b0=120) emits silence and
        // resets predictors. Reconstruct only this control word locally.
        std::fill_n(bits,4,1);
    } else {
        for (unsigned i=0;i<49;++i) bits[i]=speech::bit(unit.bits.data(),i);
    }
    float pcm[160];
    int first=unit.quality.first,total=unit.quality.total;
    mbe_setRandomState(&state->random);
    mbe_processAmbe2450Dataf(pcm,&first,&total,error,bits,&state->cur,
                           &state->prev,&state->enhanced,3);
    mbe_setRandomState(nullptr);
    speech::Result out;
    out.token=unit.token;
    out.ordinal=unit.ordinal;
    if (std::strchr(error,'E')) out.outcome=speech::Outcome::Erasure;
    else if (std::strchr(error,'R') || std::strchr(error,'M')) out.outcome=speech::Outcome::Concealed;
    else if (std::strchr(error,'T')) out.outcome=speech::Outcome::Tone;
    for (size_t n=0;n<160;++n) {
        const float value=std::isfinite(pcm[n]) ? pcm[n]*8.0f : 0;
        out.pcm[n]=static_cast<int16_t>(std::clamp(value,-32760.0f,32760.0f));
    }
    clearBytes(bits,sizeof(bits));
    clearBytes(pcm,sizeof(pcm));
    return out;
}
}
