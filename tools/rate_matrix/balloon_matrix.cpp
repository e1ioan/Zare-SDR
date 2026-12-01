// Replay independent baseband fixtures at source-declared clocks in bounded input chunks.
#include "native/balloon/discovery.h"
#include "native/horus/horus_modem.h"
#include "native/wenet/wenet_modem.h"
#include <cassert>
#include <fstream>
#include <iostream>
using namespace sdr::balloon;
int main(int argc, char** argv) {
    if (argc != 6) return 2;
    const std::string profile(argv[1]);
    const unsigned input = std::stoul(argv[2]), original = std::stoul(argv[3]);
    const auto p = profile=="classic" ? WenetProfile::Classic : profile=="v2" ? WenetProfile::V2 : WenetProfile::Horus;
    WenetConfig config{p,input,0,double(input)};
    if (!eligible(config, int(p))) { std::cout<<"INELIGIBLE\n"; return 0; }
    std::ifstream file(argv[4],std::ios::binary|std::ios::ate);
    assert(file && file.tellg() > 0);
    std::vector<std::complex<float>> base(size_t(file.tellg())/sizeof(std::complex<float>));
    file.seekg(0); file.read(reinterpret_cast<char*>(base.data()),base.size()*sizeof(base[0]));
    std::ofstream output(argv[5],std::ios::binary);
    const uint64_t total=uint64_t(base.size())*input/original;
    std::array<std::complex<float>,4032> iq;
    auto replay=[&](auto& modem) {
        for(uint64_t at=0;at<total;at+=iq.size()) {
            const size_t n=std::min<uint64_t>(total-at,iq.size());
            for(size_t j=0;j<n;++j) {
                const auto pos=(at+j)*original, k=pos/input;
                iq[j]=base[k]+(base[std::min(k+1,uint64_t(base.size()-1))]-base[k])*(float(pos%input)/input);
            }
            modem.push(iq.data(),n,at);
            WenetPacket pkt;
            while(modem.pop(pkt)) {
                size_t len=p==WenetProfile::Horus ? pkt.bytes[255] : pkt.bytes.size();
                output.write(reinterpret_cast<const char*>(pkt.bytes.data()),len);
                std::cout<<"FRAME "<<pkt.throughSample<<"\n";
            }
        }

        assert(!modem.stats().outputDrops && !modem.stats().invalidInput);
    };
    if (p==WenetProfile::Horus) { HorusModem modem(config); replay(modem); }
    else { WenetModem modem(config); replay(modem); }
    assert(output);
}
