/* Test-only harness around unmodified pinned upstream encoder/modem. */
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include "fsk.h"
#include "horus_api.h"
#include "horus_l2.h"
int main(int argc,char**argv) {
 if(argc!=4)return 2;
 FILE *in=fopen(argv[2],"rb"),*out=fopen(argv[3],"wb");if(!in||!out)return 3;
 if(!strcmp(argv[1],"encode")) {
  unsigned char packet[32],coded[128];int size=fgetc(in);
  if(size!=22&&size!=32)return 4;
  horus_l2_init();
  while(fread(packet,1,size,in)==size){int n=horus_l2_encode_tx_packet(coded,packet,size);fwrite(coded,1,n,out);}
 } else if(!strcmp(argv[1],"mod")) {
  struct FSK *f=fsk_create_hbr(48000,100,4,8,48,11595,270);
  unsigned char bits[96];COMP *iq=calloc(f->N,sizeof(COMP));
  while(fread(bits,1,96,in)==96){fsk_mod_c(f,iq,bits);fwrite(iq,sizeof(COMP),f->N,out);}
  free(iq);fsk_destroy(f);
 } else {
  struct horus *h=horus_open_advanced_sample_rate(HORUS_MODE_BINARY_V1,100,-1,48000,8);
  short *iq=calloc(horus_get_max_demod_in(h)*2,sizeof(short));char text[1024];
  int n;while((n=horus_nin(h)),fread(iq,sizeof(short)*2,n,in)==n)if(horus_rx(h,text,iq,1))fprintf(out,"%s\n",text);
  free(iq);horus_close(h);
 }
 fclose(in);fclose(out);return 0;
}
