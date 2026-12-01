// SPDX-License-Identifier: GPL-3.0-or-later
#include "consumers/ais_pool_consumer.h"
#include "test_support.h"
#include <fstream>
#include <vector>
#include <string>
#include <set>
#include <cmath>
using namespace test;
using WireSet=std::set<std::string>;

void collect(const uint8_t* bytes,WireSet& out,uint64_t first,uint64_t through) {
    CHECK(bytes[1]==0);
    for(int n=0;n<bytes[0];++n) {
        const auto* p=bytes+2+n*ais_detail::kRecoveredRecordBytes;
        uint64_t observed=0,signal=0;
        for(int j=0;j<8;++j){observed|=uint64_t(p[2+j])<<(8*j);signal|=uint64_t(p[10+j])<<(8*j);}
        CHECK(observed>=first && observed<through && signal>=first*2 && signal<=observed*2);
        auto key=std::string(1,char(p[0]));key.append(reinterpret_cast<const char*>(p+18),p[1]);
        out.insert(key);
    }
}
WireSet run(const std::vector<uint8_t>& input,bool cs16,int scale,bool cut) {
    constexpr uint64_t origin=(1ULL<<40)+511;
    auto consumer=std::make_shared<AisPoolConsumer>(1024000,162000000,8);
    IqPool pool;const auto id=cs16?attach(pool,consumer):IqPool::Handle{};
    WireSet result;AisPoolBatch batch;
    const size_t samples=cut?322944:input.size()/2;
    std::vector<uint8_t> packed(16384*4);std::vector<cf32> normalized(16384);
    for(size_t at=0;at<samples;at+=16384) {
        const auto count=uint32_t(std::min<size_t>(16384,samples-at));
        for(uint32_t n=0;n<count;++n)for(int c=0;c<2;++c){
            const double v=(double(input[2*(at+n)+c])-127.5)/127.5/scale;
            const auto code=int16_t(std::lround(v*32768));
            packed[4*n+2*c]=uint16_t(code)&255;packed[4*n+2*c+1]=uint16_t(code)>>8;
            if(c==0)normalized[n].real(float(v));else normalized[n].imag(float(v));
        }
        if(cs16){
            CHECK(pool.pushCs16(packed.data(),count*4,count,{origin+at,1024000,162000000,0})==Push::Published);
            waitFor([&]{auto p=consumer->progress();return p&&p->through==origin+at+count;});
        }else{
            BlockMeta meta;meta.first=origin+at;meta.sampleRate=1024000;meta.centerHz=162000000;
            meta.count=count;meta.sourceFormat=IqFormat::CF32_LE;if(at==0)consumer->reconfigure(meta);consumer->process(normalized.data(),meta);
        }
        while(consumer->read(batch))collect(batch.recovered.data(),result,origin,origin+at+count);
    }
    if(cs16)CHECK(pool.detach(id,1s)==Completion::Complete);
    std::array<uint8_t,ais_detail::kRecoveryTransferBytes> tail{};
    consumer->finishRecovery(tail.data());collect(tail.data(),result,origin,origin+samples);
    CHECK(consumer->stats().overflowBlocks==0);
    return result;
}
int main(int argc,char** argv){
    CHECK(argc==3);std::ifstream f(argv[1],std::ios::binary);CHECK(f.good());
    std::vector<uint8_t> bytes((std::istreambuf_iterator<char>(f)),{});
    WireSet expected;std::ifstream manifest(argv[2]);CHECK(manifest.good());std::string channel,hex;
    while(manifest>>channel>>hex){std::string key(1,char(channel=="A"?0:1));
        for(size_t i=0;i<hex.size();i+=2)key.push_back(char(std::stoi(hex.substr(i,2),nullptr,16)));
        expected.insert(key);
    }
    const auto reference=run(bytes,false,1,false);CHECK(reference==expected && expected.size()==4);
    for(int scale:{1,16,256})for(bool cs16:{false,true})for(bool cut:{false,true}){
        CHECK(run(bytes,cs16,scale,cut)==reference);
        std::printf("PASS recovery %s scale=1/%d finiteCut=%d: exact coherent wire set, large source clock valid\n",cs16?"CS16 pool":"CF32 consumer",scale,cut);
    }
}
