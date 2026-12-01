// Put each independent acarsdec audio track on a separate carrier, then channelize the complete capture.
#include "app/src/main/cpp/acars_channel_bank.h"
#include <cassert>
#include <fstream>
#include <string>
int main(int argc, char** argv) {
    if (argc!=5) return 2;
    const uint32_t rate=std::stoul(argv[1]);
    std::ifstream in(argv[2],std::ios::binary|std::ios::ate);
    assert(in && in.tellg()>0);
    std::vector<float> audio(size_t(in.tellg())/sizeof(float));
    in.seekg(0); in.read(reinterpret_cast<char*>(audio.data()),audio.size()*sizeof(float));
    const bool europe=std::string(argv[4])=="eu";
    const int64_t center=europe?131625000:130875000;
    const std::vector<int64_t> stations=europe?std::vector<int64_t>{131725000,131525000,131825000,131850000}
        :std::vector<int64_t>{131550000,130025000,130450000,131125000,131725000};
    sdr::acars_detail::ChannelBank bank;
    bank.reset(rate,center,stations.data(),stations.size());
    std::vector<std::ofstream> output;
    std::array<std::complex<double>,5> step,phase;
    for(size_t c=0;c<stations.size();++c) {
        output.emplace_back(std::string(argv[3])+std::to_string(c),std::ios::binary);
        step[c]=std::polar(1.,2*std::acos(-1.)*(stations[c]-center)/rate);
        phase[c]={1,0};
    }
    std::array<std::complex<float>,4032> block;
    std::array<float,4032> pcm;
    const size_t total=uint64_t(audio.size()/4)*rate/12000;
    for(size_t at=0;at<total;at+=block.size()) {
        size_t n=std::min(total-at,block.size());
        for(size_t j=0;j<n;++j) {
            const auto tick=uint64_t(at+j)*12000;
            size_t k=tick/rate, next=std::min(k+1,audio.size()/4-1);
            std::complex<double> combined{};
            for(size_t c=0;c<stations.size();++c) {
                const auto track=c%4;
                double x=audio[4*k+track]+(audio[4*next+track]-audio[4*k+track])*double(tick%rate)/rate;
                combined+=phase[c]*(.1+.07*x);
                phase[c]*=step[c];
            }
            block[j]=std::complex<float>(combined);
        }
        for(size_t c=0;c<stations.size();++c) {
            auto m=bank.process(c,block.data(),n,pcm.data());
            assert(m<=pcm.size());
            output[c].write(reinterpret_cast<char*>(pcm.data()),m*sizeof(float));
        }
    }
}
