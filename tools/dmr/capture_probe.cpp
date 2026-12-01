// SPDX-License-Identifier: GPL-3.0-or-later
// Host only: native CS16 capture -> the production normalized Float frontend.
// Never prints keys, payloads or inferred plaintext.
#include "dmr_iq.h"
#include "pool/iq_convert.h"
#include <fstream>
#include <iostream>
int main(int argc,char** argv) {
    if(argc!=6) {std::cerr<<"capture_probe input.cs16 rate center channel output.dis\n";return 2;}
    zare::DmrIqSource source{"capture","segment",std::stoi(argv[2]),std::stoll(argv[3]),std::stoll(argv[4]),{}};
    zare::DmrIqFrontend frontend(source);frontend.reset(0);
    zare::DmrEngine engine;engine.enableCallEvents();
    std::ifstream in(argv[1],std::ios::binary);std::ofstream out(argv[5],std::ios::binary);
    if(!in || !out)return 3;
    std::array<uint8_t,65536> bytes{};std::array<sdr::cf32,16384> iq{};
    uint64_t first=0;unsigned burstGeneration=0,burstCount=0,fecValid=0;
    while(in.read((char*)bytes.data(),bytes.size()) || in.gcount()) {
        auto n=size_t(in.gcount());if(n%4)return 4;
        if(!sdr::convertCs16(bytes.data(),n,n/4,iq.data(),iq.size()).valid)return 5;
        auto block=frontend.processCf32(iq.data(),n/4,first);first+=n/4;
        out.write((char*)block.pcm.data(),block.count*2);
        for(size_t i=0;i<block.count;++i) {
            engine.push(&block.pcm[i],1,block.first+i);
            auto& b=engine.protocol().dataBurst();
            if(b.generation!=burstGeneration) {
                burstGeneration=b.generation;++burstCount;std::array<uint8_t,12> payload{};
                bool ok=zare::dmrDataPayload(b.bits,payload);fecValid+=ok;
                std::cout<<"burst ordinal="<<block.first+i<<" type="<<b.type<<" cc="<<b.color<<" fec="<<ok<<"\n";
            }
            engine.drain();engine.drainData();engine.drainEvents();
        }
    }
    engine.finish();auto c=engine.stats();
    const auto& sig=engine.signalling();
    std::cout<<"idleCC="<<sig.idle.color<<" idleTS1="<<sig.idle.count[0]<<" idleTS2="<<sig.idle.count[1]
             <<" slotMask="<<sig.idle.slotMask<<" shortLcCount="<<sig.shortLc.count<<" shortLc="<<sig.shortLc.value
             <<" csbkCount="<<sig.control.count<<"\n";
    for(int s=0;s<2;++s) {auto i=engine.slotInfo(s);auto k=engine.keyStatus(s);
        std::cout<<"slot="<<s+1<<" valid="<<i.valid<<" source="<<i.source<<" target="<<i.target<<" cc="<<i.colorCode<<" privacy="<<i.privacy<<" algorithm="<<k[0]<<" keyId="<<k[2]<<" cryptoState="<<k[3]<<"\n";}
    std::cout<<"samples="<<first<<" frames="<<c.frames<<" emitted="<<c.emitted<<" suppressed="<<c.suppressed<<" crcFailures="<<c.crcFailures<<" signalingFailures="<<c.signalingFailures<<" privacyHeaders="<<c.privacyHeaders<<" privacyFailures="<<c.privacyFailures<<" cryptoWithheld="<<c.cryptoWithheld<<" bursts="<<burstCount<<" fecValid="<<fecValid<<"\n";
}
