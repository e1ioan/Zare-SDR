// SPDX-License-Identifier: LGPL-2.1-only
#include "codec2.h"
#include <stdlib.h>

struct m17_speech {
  struct CODEC2 *codec;
  unsigned long seed;
  int samples;
};
extern unsigned long m17_codec2_exchange_seed(unsigned long);
struct m17_speech *m17_speech_open(int mode3200) {
  struct m17_speech *s = calloc(1, sizeof(*s));
  if (!s)
    return NULL;
  s->codec = codec2_create(mode3200 ? CODEC2_MODE_3200 : CODEC2_MODE_1600);
  if (!s->codec) {
    free(s);
    return NULL;
  }
  s->samples = codec2_samples_per_frame(s->codec);
  s->seed = 1;
  return s;
}
void m17_speech_decode(struct m17_speech *s, const unsigned char *bits,
                       short *pcm) {
  unsigned long prior = m17_codec2_exchange_seed(s->seed);
  codec2_decode(s->codec, pcm, bits);
  if (s->samples == 160)
    codec2_decode(s->codec, pcm + 160, bits + 8);
  s->seed = m17_codec2_exchange_seed(prior);
}
void m17_speech_close(struct m17_speech *s) {
  if (s) {
    codec2_destroy(s->codec);
    free(s);
  }
}
