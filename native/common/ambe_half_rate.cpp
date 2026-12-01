// SPDX-License-Identifier: GPL-3.0-or-later
#include "ambe_half_rate.h"

namespace zare::speech {
namespace {
// Systematic binary Golay(23,12,7), generator x^11+x^10+x^6+x^5+x^4+x^2+1.
// The DSDcc Golay_23_12 generator rows use this orientation (0xC75).
constexpr unsigned syndrome(unsigned word) {
    for (int bit=22; bit>=11; --bit)
        if (word & (1u<<bit)) word ^= 0xc75u << (bit-11);
    return word;
}

// The perfect code has exactly 2048 syndromes: one for each error pattern
// of weight 0, 1, 2 or 3. Generate the table from the polynomial, not a
// codec lookup table. Only the information-bit distance is counted, matching
// the build-235 quality convention (extra C0 parity is intentionally ignored).
constexpr auto corrections() {
    std::array<unsigned,2048> table{};
    for (unsigned i=0;i<23;++i) {
        const auto a=1u<<i;
        table[syndrome(a)]=a;
        for (unsigned j=i+1;j<23;++j) {
            const auto b=a|(1u<<j);
            table[syndrome(b)]=b;
            for (unsigned k=j+1;k<23;++k) {
                const auto c=b|(1u<<k);
                table[syndrome(c)]=c;
            }
        }
    }
    return table;
}
constexpr auto errorPatterns=corrections();

unsigned recoverWord(unsigned word, uint8_t& count) {
    const auto correction=errorPatterns[syndrome(word)] >> 11;
    for (auto remaining=correction; remaining; remaining &= remaining-1) ++count;
    return (word>>11)^correction;
}

// The DSDcc DMR schedule visits the 18 rows of four columns in four
// passes when read by codeword: C0 occupies 24 bits, C1 23, C2/C3 25.
unsigned read(const std::array<uint8_t,9>& air, unsigned start, unsigned length) {
    unsigned value=0;
    for (unsigned n=start;n<start+length;++n)
        value=(value<<1)|bit(air.data(),4*(n%18)+n/18);
    return value;
}
void append(HalfRate& result, unsigned start, unsigned length, unsigned word) {
    for (unsigned i=0;i<length;++i)
        packBit(result.bits.data(),start+i,word>>(length-1-i));
}
}

HalfRate recoverAmbeHalfRate(const std::array<uint8_t,9>& air) {
    HalfRate result;
    const auto a=recoverWord(read(air,0,23),result.quality.first);
    // Channel whitening, seed 16*C0, recurrence modulo 2^16. It is FEC
    // framing and is independent of the selected DMR privacy algorithm.
    unsigned state=a<<4, mask=0;
    for (unsigned n=0;n<23;++n) {
        state=(173u*state+13849u)&0xffffu;
        mask=(mask<<1)|(state>>15);
    }
    result.quality.total=result.quality.first;
    const auto b=recoverWord(read(air,24,23)^mask,result.quality.total);
    append(result,0,12,a);
    append(result,12,12,b);
    append(result,24,25,read(air,47,25));
    return result;
}
}
