/* Test-only driver for unmodified GPL-3.0-or-later PiFmRds sources.
 * This file is GPL-3.0-or-later; see vendor/pifmrds/LICENSE.
 * Never linked into the Android application. */
#include <stdio.h>
#include <stdint.h>
#include <string.h>
#include <time.h>
#include "rds.h"
extern void get_rds_group(int *);
extern uint16_t crc(uint16_t);

/* Reproducible CT group; only rds.c is compiled with -Dtime=fixture_time. */
time_t fixture_time(time_t *out) {
    const time_t value = 1704067200; /* 2024-01-01 00:00 UTC */
    if (out) *out=value;
    return value;
}
int main(int argc, char **argv) {
    set_rds_pi(0xD3C2); set_rds_ps("PIFM RDS");
    set_rds_rt("INDEPENDENT RDS\r"); set_rds_ta(1);
    if (argc == 2 && !strcmp(argv[1], "bits")) {
        for (int g=0;g<110;g++) {
            int bits[104]; get_rds_group(bits);
            for (int i=0;i<104;i++) putchar('0'+bits[i]);
            putchar('\n');
        }
    } else if (argc == 2 && !strcmp(argv[1], "boundary")) {
        const uint16_t offsets[]={0x0FC,0x198,0x168,0x1B4};
        const uint16_t groups[][4]={
            {0x1111,0x2000,0x4845,0x4C4C},
            {0x1111,0x2001,0x4F21,0x0D20},
            {0x1111,0x2010,0x4E45,0x5854}};
        for(int g=0;g<3;g++) {
            for(int w=0;w<4;w++) {
                uint32_t raw=((uint32_t)groups[g][w]<<10)|((crc(groups[g][w])^offsets[w])&1023);
                for(int b=25;b>=0;b--) putchar('0'+((raw>>b)&1));
            }
            putchar('\n');
        }
    } else if (argc == 2 && !strcmp(argv[1], "version-b")) {
        /* PiFmRds does not schedule B groups. Use its CRC oracle with explicit
         * B payloads and EN 50067 Table B.1 offsets (also checked in redsea).
         * No Zare code, polynomial or fixture helper is used. */
        const uint16_t offsets[]={0x0FC,0x198,0x350,0x1B4};
        for (int g=0;g<4;g++) {
            const char *ps="PIFM RDS";
            uint16_t words[]={0xD3C2,(uint16_t)(0x0C10|g),0xD3C2,
                (uint16_t)((ps[2*g]<<8)|ps[2*g+1])};
            for (int w=0;w<4;w++) {
                uint32_t raw=((uint32_t)words[w]<<10)|((crc(words[w])^offsets[w])&1023);
                for (int b=25;b>=0;b--) putchar('0'+((raw>>b)&1));
            }
            putchar('\n');
        }
        for (int g=0;g<2;g++) {
            uint16_t words[]={0xD3C2,(uint16_t)(0x2C00|g),0xD3C2,
                (uint16_t)(g ? 0x0D20 : 0x4F4B)};
            for (int w=0;w<4;w++) {
                uint32_t raw=((uint32_t)words[w]<<10)|((crc(words[w])^offsets[w])&1023);
                for (int b=25;b>=0;b--) putchar('0'+((raw>>b)&1));
            }
            putchar('\n');
        }
    } else {
        float samples[2280];
        for(int n=0;n<1000;n++) {
            get_rds_samples(samples,2280);
            if(fwrite(samples,sizeof(float),2280,stdout)!=2280) return 1;
        }
    }
    return ferror(stdout) ? 1 : 0;
}
