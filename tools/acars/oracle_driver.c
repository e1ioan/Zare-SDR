// SPDX-License-Identifier: GPL-2.0-only
// Test-only adapter for the accompanying complete pinned acarsdec source.
#include <stdio.h>
#include <unistd.h>
#include "acarsdec.h"
#include "acars.h"
#include "msk.h"
runtime_t R;
void outputmsg(msgblk_t *b) {
 printf("%d %d ",b->chn,b->err);
 for(int i=0;i<b->txtlen;i++)printf("%02x",b->txt.raw[i]);
 printf("\n");fflush(stdout);
}
int main(int argc,char**argv) {
 if(argc!=2)return 2;
 FILE*f=fopen(argv[1],"rb");if(!f)return 3;
 channel_t channels[4]={0};R.channels=channels;R.nbch=4;
 for(int c=0;c<4;c++){channels[c].chn=c;initMsk(&channels[c]);initAcars(&channels[c]);}
 float sample[4];
 while(fread(sample,sizeof(float),4,f)==4)for(int c=0;c<4;c++){channels[c].dm_buffer=&sample[c];demodMSK(&channels[c],1);}
 fclose(f);usleep(200000);deinitAcars();return 0;
}
