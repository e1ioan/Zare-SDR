/* SPDX-License-Identifier: GPL-3.0-or-later
 * Test-only driver for UNMODIFIED pinned fsk.c. No production modem code. */
#include <stdio.h>
#include <stdlib.h>
#include "fsk.h"
int main(int argc,char **argv) {
    if(argc!=5)return 2;
    int rate=atoi(argv[2]), baud=rate/10;
    FILE *in=fopen(argv[3],"rb"),*out=fopen(argv[4],"wb");
    int deviation = baud==115200 ? 71797 : baud/2;
    struct FSK *f=fsk_create_hbr(rate,baud,10,2,rate/4-deviation,2*deviation);
    if(!in || !out || !f)return 2;
    if(argv[1][0]=='m') {
        unsigned char bits[48];COMP samples[480];
        while(fread(bits,1,48,in)==48) {
            fsk_mod_c(f,samples,bits);fwrite(samples,sizeof(COMP),480,out);
        }
    } else {
        COMP samples[500];float soft[48];
        fsk_stats_normalise_eye(f,0);
        while(fread(samples,sizeof(COMP),fsk_nin(f),in)==fsk_nin(f)) {
            fsk_demod_sd(f,soft,samples);fwrite(soft,sizeof(float),48,out);
        }
    }
    fclose(in);fclose(out);fsk_destroy(f);return 0;
}
