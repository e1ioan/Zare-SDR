/* Test-only adapter to the pinned GPL-3.0 RS reference encoder. No runtime use. */
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include "bch_ecc_mod.c"
int main(void) {
    char line[1200];RS_t rs;rs_init_RS255(&rs);
    while(fgets(line,sizeof line,stdin)) {
        size_t n=strcspn(line,"\r\n")/2;
        if(n!=320 && n!=518)return 2;
        unsigned char b[518]={0};
        for(size_t i=0;i<n;i++){unsigned v;if(sscanf(line+2*i,"%2x",&v)!=1)return 3;b[i]=v;}
        for(int channel=0;channel<2;channel++) {
            unsigned char cw[256]={0};
            for(size_t i=0;i<(n-56)/2;i++)cw[24+i]=b[56+2*i+channel];
            rs_encode(&rs,cw);
            for(int i=0;i<24;i++)b[8+24*channel+i]=cw[i];
        }
        for(size_t i=0;i<n;i++)printf("%02x",b[i]);puts("");
    }
    return 0;
}
