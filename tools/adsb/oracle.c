/* Test-only harness. Includes unmodified, pinned BSD-3-Clause dump1090.
 * The CLI/USB functions are dropped by --gc-sections; no RTL device is opened. */
#define main dump1090_unused_main
#include "dump1090.c"
#undef main
int main(int argc,char **argv) {
    if(argc!=2) return 2;
    modesInitConfig();modesInit();Modes.fix_errors=0;Modes.aggressive=0;Modes.raw=1;
    FILE *f=fopen(argv[1],"rb");if(!f)return 3;
    fseek(f,0,SEEK_END);long n=ftell(f);rewind(f);
    if(n%2 || n<0 || n>100000000) return 4;
    unsigned char *iq=malloc(n);if(fread(iq,1,n,f)!=(size_t)n)return 5;fclose(f);
    uint16_t *m=calloc(n/2+512,sizeof(uint16_t));
    for(long i=0;i<n/2;i++) {
        double a=(int)iq[2*i]-127.5,b=(int)iq[2*i+1]-127.5;
        m[i]=(uint16_t)(sqrt(a*a+b*b)*256);
    }
    detectModeS(m,n/2);free(m);free(iq);return 0;
}
