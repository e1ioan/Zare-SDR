// SPDX-License-Identifier: GPL-3.0-or-later
#include "ambe_half_rate.h"
#include <cassert>
#include <fstream>
#include <iostream>
#include <iomanip>
#include <random>
#include <string>
#ifdef DMR_TEST_MBE_ORACLE
#include "dmr.h"
extern "C" {
#include "mbelib.h"
}
#endif

using namespace zare::speech;
template<size_t N> std::array<uint8_t,N> bytes(const std::string& s) {
    assert(s.size()==2*N);
    std::array<uint8_t,N> out{};
    for (size_t i=0;i<N;++i) out[i]=std::stoi(s.substr(i*2,2),nullptr,16);
    return out;
}
#ifdef DMR_TEST_MBE_ORACLE
void compare(const std::array<uint8_t,9>& air) {
    char matrix[4][24],data[49];
    DSDcc::DSDDMR::unpackVoice(air.data(),matrix);
    int first=mbe_eccAmbe3600x2450C0(matrix);
    mbe_demodulateAmbe3600x2450Data(matrix);
    int total=first+mbe_eccAmbe3600x2450Data(matrix,data);
    auto result=recoverAmbeHalfRate(air);
    assert(!result.quality.erasure && result.quality.first==first && result.quality.total==total);
    for (unsigned i=0;i<49;++i) assert(bit(result.bits.data(),i)==unsigned(data[i]));
    assert(!(result.bits[6]&127));
}
#endif
int main(int argc,char** argv) {
    assert(argc==2);
#ifdef DMR_TEST_MBE_ORACLE
    if(std::string(argv[1])=="--generate") {
        for(const auto* s : {"000000000000000000","ffffffffffffffffff","a55ac37e19b4d2810f",
                             "800000000000000000","000000000000000001","123456789abcdef012",
                             "555555555555555555","aaaaaaaaaaaaaaaaaa","a45ac37e19b4d2810f",
                             "a55bc37f19b4d2810f","a55ac37e99b4d2810f",
                             "220002040220404400","8606026ca6044084c9",
                             "ddddffffdfbfbbffbb","a6e65f2a5d6dbabae3"}) {
            auto air=bytes<9>(s);
            char matrix[4][24],data[49];
            DSDcc::DSDDMR::unpackVoice(air.data(),matrix);
            const int first=mbe_eccAmbe3600x2450C0(matrix);
            mbe_demodulateAmbe3600x2450Data(matrix);
            const int total=first+mbe_eccAmbe3600x2450Data(matrix,data);
            std::array<uint8_t,7> packed{};
            for (unsigned i=0;i<49;++i) packBit(packed.data(),i,data[i]);
            std::cout<<s<<" ";
            for(auto v:packed) std::cout<<std::hex<<std::setfill('0')<<std::setw(2)<<unsigned(v);
            std::cout<<std::dec<<" "<<first<<" "<<total<<"\n";
        }
        return 0;
    }
#endif
    std::ifstream f(argv[1]);
    assert(f);
    std::string air,packed;
    unsigned first,total,count=0;
    while (f>>air>>packed>>first>>total) {
        auto input=bytes<9>(air);
        auto result=recoverAmbeHalfRate(input);
        assert(result.bits==bytes<7>(packed));
        assert(result.quality.first==first && result.quality.total==total && !result.quality.erasure);
#ifdef DMR_TEST_MBE_ORACLE
        compare(input);
#endif
        ++count;
    }
    assert(count>=8 && f.eof());
    std::cout<<"Fixed shared half-rate vectors: "<<count<<" passed\n";
#ifdef DMR_TEST_MBE_ORACLE
    const auto golden=bytes<9>("a55ac37e19b4d2810f");
    compare(golden);
    size_t exhaustive=1;
    for (int i=0;i<72;++i) {
        auto a=golden;
        a[i/8]^=1u<<(7-i%8);
        compare(a);++exhaustive;
        for (int j=i+1;j<72;++j) {
            auto b=a;b[j/8]^=1u<<(7-j%8);
            compare(b);++exhaustive;
            for (int k=j+1;k<72;++k) {
                auto c=b;c[k/8]^=1u<<(7-k%8);
                compare(c);++exhaustive;
            }
        }
    }
    std::mt19937 random(235);
    for (int n=0;n<100000;++n) {
        std::array<uint8_t,9> input;
        for (auto& v:input) v=random();
        compare(input);
    }
    std::cout<<"Build-235 recovery oracle: "<<exhaustive+100000<<" exact bits/counts (including damaged words)\n";
#endif
}
