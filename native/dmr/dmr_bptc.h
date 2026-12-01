// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once
#include "fec.h"
#include <algorithm>
#include <array>
#include <cstdint>
namespace zare {
// BPTC(128,77): seven extended-Hamming rows and an even column-parity row.
// A product-code word has minimum distance 8. A radius-3 correction is unique.
// This corrects code bits only; the caller must still validate the LC checksum.
class DmrBptc {
    struct Pair { uint64_t syndrome; uint8_t a,b; };
    std::array<uint64_t,128> columns{};
    // Fixed 128 KiB lookup, initialized once on the decoder worker; no per-call allocation.
    std::array<Pair,8128> pairs{};
    uint64_t syndrome(const unsigned char* bits) const {
        uint64_t s=0;
        for(unsigned i=0;i<128;++i)if(bits[i]&1)s^=columns[i];
        return s;
    }
public:
    DmrBptc() {
        DSDcc::Hamming_16_11_4 h;
        for(unsigned i=0;i<128;++i) {
            unsigned row=i/16,col=i%16;
            uint64_t s=uint64_t(1)<<(35+col);
            if(row<7) {
                unsigned char input[11]={},encoded[16]={};
                if(col<11)input[col]=1;
                h.encode(input,encoded);
                for(unsigned p=0;p<5;++p)
                    if(encoded[11+p] ^ (col==11+p))s^=uint64_t(1)<<(row*5+p);
            }
            columns[i]=s;
        }
        size_t n=0;
        for(unsigned a=0;a<128;++a)for(unsigned b=a+1;b<128;++b)
            pairs[n++]={columns[a]^columns[b],uint8_t(a),uint8_t(b)};
        std::sort(pairs.begin(),pairs.end(),[](const Pair&a,const Pair&b){return a.syndrome<b.syndrome;});
    }
    bool correct(unsigned char* bits) const {
        const auto s=syndrome(bits);if(!s)return true;
        for(unsigned i=0;i<128;++i)if(columns[i]==s){bits[i]^=1;return true;}
        auto find=[&](uint64_t value)->const Pair* {
            auto p=std::lower_bound(pairs.begin(),pairs.end(),value,[](const Pair& p,uint64_t v){return p.syndrome<v;});
            return p!=pairs.end() && p->syndrome==value ? &*p : nullptr;
        };
        if(auto p=find(s)){bits[p->a]^=1;bits[p->b]^=1;return true;}
        for(unsigned i=0;i<128;++i)if(auto p=find(s^columns[i])) {
            if(i==p->a || i==p->b)continue;
            bits[i]^=1;bits[p->a]^=1;bits[p->b]^=1;return true;
        }
        return false;
    }
};
inline bool correctDmrBptc(unsigned char* bits) {
    static const DmrBptc code;
    return code.correct(bits);
}
}
