// SPDX-License-Identifier: GPL-3.0-or-later
// Compiled separately for 128/256 bits against unmodified pinned tiny-AES-c.
// CMake gives every variant's externally visible symbol a distinct name.
#include "aes.h"
#include <stddef.h>
#include <stdint.h>
static void erase(void* value,size_t n) {volatile uint8_t* p=value;while(n--)*p++=0;}
void ZARE_AES_BLOCK(const uint8_t* key,uint8_t* block) {
    struct AES_ctx ctx={0};AES_init_ctx(&ctx,key);AES_ECB_encrypt(&ctx,block);erase(&ctx,sizeof(ctx));
}
void ZARE_AES_STREAM(const uint8_t* key,uint8_t* iv,uint8_t* out,size_t n) {
    struct AES_ctx ctx={0};AES_init_ctx(&ctx,key);
    AES_ECB_encrypt(&ctx,iv); // DMRA OFB initial block is discarded
    for(size_t pos=0;pos<n;pos+=16) {
        AES_ECB_encrypt(&ctx,iv);
        for(size_t i=0;i<16 && pos+i<n;++i)out[pos+i]=iv[i];
    }
    erase(&ctx,sizeof(ctx));
}
