// SPDX-License-Identifier: LGPL-2.1-or-later
#include "aes.h"

void M17_BLOCK(const uint8_t *key, uint8_t block[16]) {
  struct AES_ctx schedule;
  AES_init_ctx(&schedule, key);
  AES_ECB_encrypt(&schedule, block);
  volatile uint8_t *p = (volatile uint8_t *)&schedule;
  for (size_t i = 0; i < sizeof(schedule); ++i)
    p[i] = 0;
}
