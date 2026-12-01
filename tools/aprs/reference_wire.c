/* Test-only driver for unmodified Dire Wolf 1.7 AX.25/FCS routines.
 * This wrapper is original Zare test code; it is not linked into Android. */
#include "direwolf.h"
#include <stdio.h>
#include <string.h>
#include "ax25_pad.h"
#include "fcs_calc.h"
int main(void) {
    char line[2048]; unsigned char bytes[AX25_MAX_PACKET_LEN];
    while (fgets(line, sizeof(line), stdin)) {
        line[strcspn(line,"\r\n")]=0;
        packet_t p=ax25_from_text(line,1);
        if (!p) return 2;
        int n=ax25_pack(p,bytes);
        unsigned short crc=fcs_calc(bytes,n);
        for(int i=0;i<n;i++) printf("%02x",bytes[i]);
        printf("%02x%02x\n",crc&255,crc>>8);
        ax25_delete(p);
    }
    return 0;
}
