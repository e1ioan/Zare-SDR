// SPDX-License-Identifier: GPL-3.0-or-later
// Test only: pinned MMDVMHost encoding + OpenSSL AES (not Zare's AES/FEC).
// Includes GPL-2.0-or-later AMBEFEC.cpp to use its independent AMBE interleave
// and PRNG tables. This fixture tool is never linked into Android.
#include "AMBEFEC.cpp"
#include "BPTC19696.h"
#include "DMREmbeddedData.h"
#include "DMREMB.h"
#include "DMRLC.h"
#include "RS129.h"
#include "DMRSlotType.h"
#include "DMRDefines.h"
#include "CRC.h"
#include <openssl/evp.h>
#include <openssl/provider.h>
#include <array>
#include <cstring>
#include <fstream>
#include <string>
#include <vector>
#include <stdexcept>
using Bytes=std::array<unsigned char,9>;
void bit(unsigned char* p,int n,int v) {p[n/8]=(p[n/8]&~(1<<(7-n%8)))|((v&1)<<(7-n%8));}
int get(const unsigned char* p,int n) {return (p[n/8]>>(7-n%8))&1;}
std::array<int,49> unpack(const Bytes& b) {
    unsigned a=0,c=0,d=0,x=0;
    for(int i=0;i<24;++i)a=(a<<1)|get(b.data(),DMR_A_TABLE[i]);
    for(int i=0;i<23;++i)c=(c<<1)|get(b.data(),DMR_B_TABLE[i]);
    for(int i=0;i<25;++i)d=(d<<1)|get(b.data(),DMR_C_TABLE[i]);
    CGolay24128::decode24128(a,x);
    auto y=CGolay24128::decode23127(c^(PRNG_TABLE[x]>>1));
    std::array<int,49> v{};
    for(int i=0;i<12;++i){v[i]=(x>>(11-i))&1;v[12+i]=(y>>(11-i))&1;}
    for(int i=0;i<25;++i)v[24+i]=(d>>(24-i))&1;
    return v;
}
Bytes pack(const std::array<int,49>& v) {
    unsigned x=0,y=0,c=0;
    for(int i=0;i<12;++i){x=x*2+v[i];y=y*2+v[12+i];}
    for(int i=0;i<25;++i)c=c*2+v[24+i];
    unsigned a=CGolay24128::encode24128(x),b=(CGolay24128::encode23127(y)^PRNG_TABLE[x])>>1;
    Bytes out{};for(int i=0;i<24;++i)bit(out.data(),DMR_A_TABLE[i],a>>(23-i));
    for(int i=0;i<23;++i)bit(out.data(),DMR_B_TABLE[i],b>>(22-i));
    for(int i=0;i<25;++i)bit(out.data(),DMR_C_TABLE[i],c>>(24-i));return out;
}
void symbol(FILE* f,int dibit) {int16_t levels[]={6000,18000,-6000,-18000};for(int i=0;i<10;++i)fwrite(&levels[dibit],2,1,f);}
void burst(FILE* f,const unsigned char* p,int slot,bool mobile) {
    const int map[]={0,7,8,9,1,10,11,12,2,13,14,15,3,16,4,17,18,19,5,20,21,22,6,23};
    if(mobile){int16_t zero=0;for(int i=0;i<120;++i)fwrite(&zero,2,1,f);}
    else {int b[24]={1,slot,0,0};b[4]=b[0]^b[1]^b[2];b[5]=b[1]^b[2]^b[3];b[6]=b[0]^b[1]^b[3];for(int i=0;i<24;i+=2)symbol(f,b[map[i]]*2+b[map[i+1]]);}
    for(int i=0;i<264;i+=2)symbol(f,get(p,i)*2+get(p,i+1));
}
uint32_t nextMi(uint32_t input) {for(int i=0;i<32;++i){uint32_t parity=__builtin_parity(input&0x80200003U);input=input*2+parity;}return input;}
uint32_t nextArc4Mi(uint32_t input) {for(int i=0;i<32;++i)input=input*2+__builtin_parity(input&0x8000000aU);return input;}
int main(int argc,char** argv) {
    if(argc!=4)return 2; // output.dis, mode, reference.ambe.csv
    const std::string mode=argv[2];const bool mobile=mode.find("mobile")!=std::string::npos;
    // Test oracle: known MSB-first 48-bit masks, independent of Zare code.
    const bool bp = mode == "bp-1" || mode == "bp-42" || mode == "bp-42-mobile" || mode == "bp-255";
    const uint64_t bpMask = mode=="bp-1" ? 0x1f001f001f00ULL :
                            (mode=="bp-42" || mode=="bp-42-mobile") ? 0xe20de22de22dULL : 0x980698f698f6ULL;
    const bool arc4=mode.find("arc4")!=std::string::npos;
    const bool aes128=mode.find("aes128")!=std::string::npos;
    const bool clear=mode=="clear" || mode=="clear-term" || mode=="clear-silence" || mode=="mobile-clear";
    const bool mixed=mode=="mixed-aes"; // test: distinct clear TS1 / protected TS2 callers
    const bool flagsClear=clear || mode.find("clear-flags")!=std::string::npos;
    std::ifstream in(argv[3]);std::string line;std::vector<std::array<int,49>> voice;
    while(std::getline(in,line)){if(line.size()<18)continue;Bytes b{};for(int i=0;i<9;++i)b[i]=std::stoul(line.substr(i*2,2),nullptr,16);voice.push_back(unpack(b));}
    if(voice.size()<432)return 3;
    FILE* f=fopen(argv[1],"wb");if(!f)return 4;
    for(int i=0;i<480;++i)symbol(f,i%2?1:3);
    unsigned char key[32];for(int i=0;i<32;++i)key[i]=i;uint32_t mi=0x12345678;
    unsigned char pi[12]={0x25,0x10,7,0x12,0x34,0x56,0x78,0,0,92};
    if(aes128)pi[0]=0x24;
    if(arc4)pi[0]=0x21;
    if(mode.find("wrong-id")!=std::string::npos)pi[2]=8;
    if(mode.find("wrong-target")!=std::string::npos)pi[9]=93;
    if(mode.find("unsupported")!=std::string::npos)pi[0]=0x26;
    if(mode.find("wrong-fid")!=std::string::npos)pi[1]=0;
    CCRC::addCCITT162(pi,12);pi[10]^=0x69;pi[11]^=0x69;
    if(mode.find("bad-crc")!=std::string::npos)pi[10]^=1;
    for(int head=0;head<3;++head)for(int slot=0;slot<2;++slot) {
        if(mobile && slot==0){int16_t zero=0;for(int i=0;i<1440;++i)fwrite(&zero,2,1,f);continue;}
        unsigned char p[33]={};
        for(int i=0;i<7;++i)p[13+i]|=(mobile?MS_SOURCED_DATA_SYNC:BS_SOURCED_DATA_SYNC)[i];
        CDMRSlotType st;st.setColorCode(4);st.setDataType(slot==1 && !clear && !bp && mode.find("missing")==std::string::npos?0:9);st.getData(p);
        CBPTC19696 fec;fec.encode(pi,p);
        if(mode.find("bad-fec")!=std::string::npos)for(int i=0;i<12;++i)p[i]^=0xff;
        burst(f,p,slot,mobile && slot==1);
    }
    OSSL_PROVIDER* legacy=nullptr;EVP_CIPHER* rc4=nullptr;
    if(arc4){OSSL_PROVIDER_load(nullptr,"default");legacy=OSSL_PROVIDER_load(nullptr,"legacy");rc4=EVP_CIPHER_fetch(nullptr,"RC4",nullptr);if(!legacy || !rc4)return 6;}
    for(int sf=0;sf<24;++sf) {
        unsigned char iv[16]={},zeros[382]={},ks[382]={};auto step=mi;
        for(int i=0;i<4;++i){for(int j=0;j<4;++j)iv[i*4+j]=step>>(24-j*8);step=nextMi(step);}
        auto ctx=EVP_CIPHER_CTX_new();int n=0;
        if(arc4) {
            unsigned char combined[9];memcpy(combined,key,5);for(int i=0;i<4;++i)combined[5+i]=mi>>(24-i*8);
            if(!ctx || EVP_EncryptInit_ex(ctx,rc4,nullptr,nullptr,nullptr)!=1 || EVP_CIPHER_CTX_set_key_length(ctx,9)!=1 || EVP_EncryptInit_ex(ctx,nullptr,nullptr,combined,nullptr)!=1 || EVP_EncryptUpdate(ctx,ks,&n,zeros,382)!=1 || n!=382)return 5;
        } else if(!ctx || EVP_EncryptInit_ex(ctx,aes128?EVP_aes_128_ofb():EVP_aes_256_ofb(),nullptr,key,iv)!=1 || EVP_EncryptUpdate(ctx,ks,&n,zeros,160)!=1 || n!=160)return 5;
        EVP_CIPHER_CTX_free(ctx);mi=arc4?nextArc4Mi(mi):nextMi(mi);
        for(int b=0;b<6;++b)for(int slot=0;slot<2;++slot) {
            if(mobile && slot==0){int16_t zero=0;for(int i=0;i<1440;++i)fwrite(&zero,2,1,f);continue;}
            unsigned char p[33];memcpy(p,DMR_SILENCE_DATA+2,33);
            const bool clearIndicators=clear || (flagsClear && slot==1) || (mixed && slot==0);
            unsigned char lc[9]={0,0,static_cast<unsigned char>(clearIndicators?0:0x40),0,0,92,3,0x92,0x12};
            if(mixed && slot==0){lc[5]=91;lc[8]=0x11;}
            if (bp || mode.find("moto-private")!=std::string::npos) {
                lc[1]=0x10;
                if (mode=="bp-255" || mode.find("moto-private")!=std::string::npos) lc[0]=3;  // Motorola private call
            }
            CDMRLC control(lc);CDMREmbeddedData emb;emb.setLC(control);
            if(b==0)for(int i=0;i<7;++i)p[13+i]=(p[13+i]&~SYNC_MASK[i])|(mobile?MS_SOURCED_AUDIO_SYNC:BS_SOURCED_AUDIO_SYNC)[i];
            else {CDMREMB e;e.setColorCode(4);e.setPI(!clearIndicators);e.setLCSS(emb.getData(p,b));e.getData(p);}
            for(int frame=0;frame<3;++frame) {
                auto bits=voice[sf*18+b*3+frame];
                const bool silence=mode.find("silence")!=std::string::npos && (sf*18+b*3+frame)%23==5;
                if(silence)for(int i=0;i<49;++i)bits[i]=(0xf801a99f8ce080ULL>>(55-i))&1;
                if (bp) {
                    for (int bit=0; bit<48; ++bit) bits[bit] ^= (bpMask >> (47-bit)) & 1;
                } else if(!clear && !(mixed && slot==0) && !silence)for(int i=0;i<49;++i)bits[i]^=(ks[(arc4?256:16)+(b*3+frame)*7+i/8]>>(7-i%8))&1;
                auto raw=pack(bits);for(int i=0;i<72;++i){int pos=frame*72+i;bit(p,pos<108?pos:pos+48,get(raw.data(),i));}
            }
            if(mode.find("lost-sync")!=std::string::npos && sf==10 && b==0)for(int i=13;i<20;++i)p[i]=0;
            burst(f,p,slot,mobile);
        }
    }
    if(mode.find("term")!=std::string::npos)for(int repeat=0;repeat<3;++repeat)for(int slot=0;slot<2;++slot) {
        unsigned char p[33]={};for(int i=0;i<7;++i)p[13+i]|=BS_SOURCED_DATA_SYNC[i];
        unsigned char lc[12]={0,0,static_cast<unsigned char>(clear?0:0x40),0,0,92,3,0x92,0x12};
        if(mode=="wrong-term")lc[8]^=1;
        unsigned char parity[4];CRS129::encode(lc,9,parity);
        for(int i=0;i<3;++i)lc[9+i]=parity[2-i]^0x99;
        if(mode=="bad-term")lc[10]^=1;
        CBPTC19696 fec;fec.encode(lc,p);CDMRSlotType st;st.setColorCode(4);st.setDataType(2);st.getData(p);
        burst(f,p,slot,false);
    }
    EVP_CIPHER_free(rc4);if(legacy)OSSL_PROVIDER_unload(legacy);
    return fclose(f);
}
