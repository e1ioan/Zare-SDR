// Test-only adapter; links a separately fetched, pinned DSD-neo checkout.
#include "m17_algorithms.h"
#include <dsd-neo/crypto/aes.h>
#include <stdint.h>
__attribute__((visibility("default"))) int
oracle(int profile, const uint8_t *key, const uint8_t meta[14], uint16_t fn,
       uint8_t payload[16]) {
  if (profile <= 3) {
    uint8_t input[128], output[128];
    uint32_t seed = 0;
    for (int i = 0; i < profile; i++)
      seed = seed * 256 + key[i];
    for (int i = 0; i < 128; i++)
      input[i] = (payload[i / 8] >> (7 - i % 8)) & 1;
    if (m17_scrambler_apply_bits(profile - 1, seed, fn, input, output, 128))
      return 0;
    for (int i = 0; i < 16; i++) {
      payload[i] = 0;
      for (int j = 0; j < 8; j++)
        payload[i] = (payload[i] << 1) | output[i * 8 + j];
    }
  } else {
    uint8_t counter[16];
    m17_aes_build_counter(meta, fn, counter);
    aes_ctr_xcrypt_bytes(counter, key, payload,
                         (dsd_aes_key_size)(128 + 64 * (profile - 4)), 16);
  }
  return 1;
}
