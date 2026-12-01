// SPDX-License-Identifier: GPL-3.0-or-later
// TEST ONLY. Independent encoding by pinned MMDVMHost (GPL-2.0-or-later).
// Generates protocol/silence or externally supplied AMBE reburst fixtures.
// Synthetic modulation is not captured-RF or human listening acceptance.
#include "DMREmbeddedData.h"
#include "DMREMB.h"
#include "DMRLC.h"
#include "DMRSlotType.h"
#include "DMRDefines.h"
#include "Hamming.h"
#include <array>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <string>
#include <vector>
#include <fstream>
namespace {
const int placement[24]={0,7,8,9,1,10,11,12,2,13,14,15,3,16,4,17,18,19,5,20,21,22,6,23};
void symbol(FILE* file,int dibit) {
    const int16_t levels[4]={6000,18000,-6000,-18000};
    int16_t sample=levels[dibit];for(int n=0;n<10;++n)fwrite(&sample,2,1,file);
}
void cach(FILE* file,int slot) {
    // ETSI TACT Hamming(7,4): activity, channel, LCSS=00, then parity.
    int b[24]={1,slot,0,0};
    b[4]=b[0]^b[1]^b[2];b[5]=b[1]^b[2]^b[3];b[6]=b[0]^b[1]^b[3];
    for(int i=0;i<24;i+=2)symbol(file,2*b[placement[i]]+b[placement[i+1]]);
}
}
int main(int argc,char**argv) {
    if(argc!=3 && argc!=4) {fprintf(stderr,"generator output.dis dual|private|protected|pi-only|so-only|unknown|corrupt|transition\n");return 2;}
    std::vector<std::array<unsigned char,9>> voice;
    if(argc==4) {
        std::ifstream input(argv[3]);std::string line;
        while(std::getline(input,line)) {
            if(line.size()<18)return 4;
            std::array<unsigned char,9> bytes{};
            for(int n=0;n<9;++n)bytes[n]=std::stoul(line.substr(n*2,2),nullptr,16);
            voice.push_back(bytes);
        }
        if(voice.size()<432)return 4;
    }
    std::string mode=argv[2];
    if(mode.rfind("repeater-",0)!=0 && mode.rfind("handheld-",0)!=0 && mode.rfind("aux-",0)!=0 && mode!="dual" && mode!="private" && mode!="protected" && mode!="pi-only" && mode!="so-only" && mode!="unknown" && mode!="corrupt" && mode!="transition")return 2;
    const bool handheld=mode.rfind("handheld-",0)==0;
    const bool repeater=mode.rfind("repeater-",0)==0;
    const int streamSlot=mode.find("slot2")!=std::string::npos?1:0;
    FILE* file=fopen(argv[1],"wb");if(!file)return 3;
    for(int n=0;n<480;++n)symbol(file,n%2?1:3); // 4800-sample acquisition preamble
    for(int sf=0;sf<24;++sf) {
        for(int burst=0;burst<6;++burst)for(int slot=0;slot<2;++slot) {
            if(handheld && slot!=streamSlot) {
                int16_t zero=0;for(int n=0;n<1440;++n)fwrite(&zero,2,1,file);
                continue;
            }
            const bool integrityTarget=handheld || (repeater && slot==1);
            unsigned char payload[33];memcpy(payload,DMR_SILENCE_DATA+2,33);
            bool auxiliaryMode=mode.rfind("aux-",0)==0;
            bool auxiliary=slot==1 && auxiliaryMode && (mode=="aux-orphan" || (mode=="aux-expire" ? sf>0 : sf%6!=0));
            if(mode=="aux-transition" && (sf==8 || sf==16))auxiliary=false;
            bool protectedCall=(slot==1 || handheld) && (mode.find("protected")!=std::string::npos || mode.find("pi-only")!=std::string::npos || mode.find("so-only")!=std::string::npos || ((mode=="aux-protected") || (mode=="aux-transition" && sf>=8 && sf<16) || (mode=="protected" || mode=="pi-only" || mode=="so-only" || (mode=="transition" && sf>=8 && sf<16))));
            uint32_t source=slot==0?123001:234002,destination=slot==0?91:92;
            if(((mode=="transition" || mode=="aux-transition") && sf>=16 || mode=="aux-header" && sf>=12) && slot==1) {source=345003;destination=93;}
            if(handheld) {source=234002;destination=92;}
            unsigned char lc[9]={static_cast<unsigned char>(slot==1 && mode=="private" ?3:0),0,static_cast<unsigned char>(protectedCall && mode.find("pi-only")==std::string::npos?0x40:0),
                0,0,static_cast<unsigned char>(destination),
                static_cast<unsigned char>(source>>16),static_cast<unsigned char>(source>>8),static_cast<unsigned char>(source)};
            if(auxiliary) {
                lc[0]=static_cast<unsigned char>(4+(sf%5));lc[1]=0;
                lc[2]=0x40; // arbitrary auxiliary data MUST NOT become SO privacy
                for(int i=3;i<9;++i)lc[i]=static_cast<unsigned char>('A'+i);
            }
            // Exact vendor/opcode gate regression, independently encoded by MMDVM.
            if(integrityTarget && mode.find("motorola")!=std::string::npos) {
                lc[1]=mode.find("unknown-fid")!=std::string::npos ? 0x11 : 0x10;
                lc[2]|=0x20; // observed TX interrupt service bit, not privacy (0x40)
                if(mode.find("unknown-opcode")!=std::string::npos)lc[0]=1;
                if(mode.find("unknown-pf")!=std::string::npos)lc[0]|=0x80;
            }
            CDMRLC control(lc);CDMREmbeddedData embedded;embedded.setLC(control);
            if(burst==0) {
                for(int i=0;i<7;++i)payload[13+i]=(payload[13+i]&~SYNC_MASK[i])|(handheld ? (mode.find("direct-slot1")!=std::string::npos ? DIRECT_SLOT1_AUDIO_SYNC[i] : (mode.find("direct-slot2")!=std::string::npos ? DIRECT_SLOT2_AUDIO_SYNC[i] : MS_SOURCED_AUDIO_SYNC[i])) : BS_SOURCED_AUDIO_SYNC[i]);
            }else {
                unsigned char lcss=embedded.getData(payload,burst);
                CDMREMB emb;emb.setColorCode(integrityTarget && mode.find("color-jump")!=std::string::npos && sf==10 && burst==5 ? 6 : 4);emb.setPI(protectedCall && mode.find("so-only")==std::string::npos && mode!="aux-protected" && mode!="aux-transition");
                emb.setLCSS(((slot==1 && mode=="unknown") || (handheld && mode.find("unknown")!=std::string::npos)) ? 0 : lcss);emb.getData(payload);
                if((slot==1 && mode=="corrupt") || (handheld && mode.find("corrupt")!=std::string::npos)) {payload[15]^=0xFF;payload[16]^=0xFF;}
            }
            if(protectedCall) {
                // Distinct non-speech marker, not encrypted content or keys.
                // Every 72-bit voice frame is 0x1B repeated nine times.
                for(int bit=0;bit<264;++bit)if(bit<108 || bit>=156) {
                    int voiceBit=bit<108?bit:bit-48;
                    unsigned char mask=1<<(7-bit%8);
                    payload[bit/8]=(payload[bit/8]&~mask)|(((0x1B>>(7-voiceBit%8))&1)?mask:0);
                }
            }
            if(mode=="aux-header" && sf==8 && burst==0 && slot==1) {
                for(int i=0;i<7;++i)payload[13+i]=(payload[13+i]&~SYNC_MASK[i])|BS_SOURCED_DATA_SYNC[i];
                CDMRSlotType type;type.setColorCode(4);type.setDataType(DT_VOICE_LC_HEADER);type.getData(payload);
            }
            if(mode=="aux-corrupt" && auxiliary && sf%6==2) {payload[15]^=0xFF;payload[16]^=0xFF;}
            if(handheld && !voice.empty() && !protectedCall) {
                for(int bit=0;bit<216;++bit) {
                    const int airBit=bit<108?bit:bit+48;
                    const unsigned char byte=voice[(sf*6+burst)*3+bit/72][bit%72/8];
                    const unsigned char mask=1<<(7-airBit%8);
                    payload[airBit/8]=(payload[airBit/8]&~mask)|(((byte>>(7-bit%8))&1)?mask:0);
                }
            }
            // Independent encoded matrix error placement: column-major air
            // interleave maps matrix[row*16+col] to col*8+row.
            if(integrityTarget && mode.find("parity")!=std::string::npos && burst>=1 && burst<=4) {
                if(mode.find("parity-badcrc")!=std::string::npos) {
                    bool matrix[128]={};
                    for(int part=0;part<4;++part) {
                        unsigned char fragment[33]={};embedded.getData(fragment,part+1);
                        for(int bit=0;bit<32;++bit) {
                            const int serial=part*32+bit,index=serial/8+(serial%8)*16;
                            matrix[index]=(fragment[(116+bit)/8]>>(7-(116+bit)%8))&1;
                        }
                    }
                    // Wrong checksum, with fully re-encoded valid row/column
                    // parity. Single final-row repair must never bypass CRC.
                    matrix[42]=!matrix[42];
                    for(int row=0;row<7;++row)CHamming::encode16114(matrix+row*16);
                    for(int col=0;col<16;++col) {matrix[112+col]=false;for(int row=0;row<7;++row)matrix[112+col]^=matrix[row*16+col];}
                    for(int bit=0;bit<32;++bit) {
                        const int serial=(burst-1)*32+bit,index=serial/8+(serial%8)*16,air=116+bit;
                        const unsigned char mask=1<<(7-air%8);
                        payload[air/8]=(payload[air/8]&~mask)|(matrix[index]?mask:0);
                    }
                }
                std::vector<int> errors={112};
                const auto column=mode.find("parity-col-");
                if(column!=std::string::npos) {
                    const int col=std::stoi(mode.substr(column+11));
                    if(col<0 || col>15)return 5;errors={112+col};
                }
                if(mode.find("parity2")!=std::string::npos)errors.push_back(113);
                if(mode.find("parity3")!=std::string::npos)errors={112,113,114};
                if(mode.find("parity4")!=std::string::npos)errors={112,113,114,115};
                if(mode.find("parity-row2")!=std::string::npos)errors={0,1};
                if(mode.find("parity-row3")!=std::string::npos)errors={0,1,2};
                if(mode.find("parity-rowmix3")!=std::string::npos)errors={0,1,113};
                if(mode.find("parity-mixed")!=std::string::npos)errors={5,118};
                for(int index:errors) {
                    const int serial=(index%16)*8+index/16;
                    if(serial/32==burst-1) {
                        const int bit=116+serial%32;payload[bit/8]^=1<<(7-bit%8);
                    }
                }
            }
            if(handheld) {int16_t zero=0;for(int n=0;n<120;++n)fwrite(&zero,2,1,file);}
            else cach(file,slot);
            for(auto byte:payload)for(int shift=6;shift>=0;shift-=2)symbol(file,(byte>>shift)&3);
        }
    }
    int result=fclose(file);return result==0?0:3;
}
