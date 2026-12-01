// SPDX-License-Identifier: GPL-3.0-or-later
// Test-only independent oracle; upstream MMDVMHost is not an app dependency.
#include "DMREmbeddedData.h"
#include "DMRLC.h"
#include "Hamming.h"
#include "CRC.h"
#include <fstream>
#include <iostream>
#include <string>
#include <sstream>
#include <iomanip>
#include <cstring>
int main(int argc,char**argv) {
 if(argc!=2)return 2;
 std::ifstream in(argv[1]);std::string line;int checked=0,rejected=0,repaired=0;
 while(std::getline(in,line)) {
  auto r=line.find("\"raw\":\"");auto l=line.find("\"lc\":\"");
  if(r==std::string::npos||l==std::string::npos)return 3;
  auto matrix=line.substr(r+7,128),expected=line.substr(l+6,18);
  CDMREmbeddedData oracle;
  for(int part=0;part<4;++part) {
   unsigned char burst[33]={};
   for(int i=0;i<32;++i) {
    int bit=part*32+i,index=bit/8+(bit%8)*16;
    if(matrix[index]=='1')burst[(116+i)/8]|=1<<(7-(116+i)%8);
   }
   oracle.addData(burst,part==0?1:part==3?2:3);
  }
  unsigned char bytes[9]={};
  if(!oracle.getRawData(bytes)) {
   ++rejected;
   // Independent re-encoding verifies the claimed LC (including its checksum)
   // against ORIGINAL received bits. The distance-eight product code has a
   // unique codeword within three errors; do not reuse Zare's corrected matrix.
   for(int b=0;b<9;++b)bytes[b]=static_cast<unsigned char>(std::stoul(expected.substr(2*b,2),nullptr,16));
   CDMRLC control(bytes);CDMREmbeddedData encoder;encoder.setLC(control);
   int distance=0;
   for(int part=0;part<4;part++) {
    unsigned char burst[33]={};encoder.getData(burst,part+1);
    for(int i=0;i<32;i++) {
     const int serial=part*32+i,index=serial/8+(serial%8)*16;
     const int encoded=(burst[(116+i)/8]>>(7-(116+i)%8))&1;
     distance+=encoded!=(matrix[index]=='1');
    }
   }
   if(distance<1 || distance>3)return 8; // unique bounded radius of distance-8 BPTC
   ++repaired;
  } else ++checked;
  std::ostringstream actual;for(auto b:bytes)actual<<std::hex<<std::setw(2)<<std::setfill('0')<<(int)b;
  if(actual.str()!=expected) {std::cerr<<actual.str()<<" != "<<expected<<"\n";return 4;}
 }
 std::cout<<"independent LC matches="<<checked<<" rejected="<<rejected<<" repaired="<<repaired<<"\n";
 return checked>=10 ? 0:5;
}
