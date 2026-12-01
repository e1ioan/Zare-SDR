// SPDX-License-Identifier: GPL-3.0-or-later
// Link the production Codec 2 objects with --wrap for malloc/calloc/free.
#include <stdio.h>
#include <stdlib.h>

struct m17_speech;
extern struct m17_speech *m17_speech_open(int mode3200);
extern void m17_speech_close(struct m17_speech *speech);
extern void *__real_malloc(size_t size);
extern void *__real_calloc(size_t n, size_t size);
extern void __real_free(void *ptr);

static int attempts, fail_at, live;
void *__wrap_malloc(size_t size) {
    if (++attempts == fail_at) return NULL;
    void *p = __real_malloc(size);
    if (p) ++live;
    return p;
}
void *__wrap_calloc(size_t n, size_t size) {
    if (++attempts == fail_at) return NULL;
    void *p = __real_calloc(n, size);
    if (p) ++live;
    return p;
}
void __wrap_free(void *p) {
    if (p) --live;
    __real_free(p);
}
int main(void) {
    for (int mode = 0; mode <= 1; ++mode) {
        attempts = fail_at = 0;
        struct m17_speech *s = m17_speech_open(mode);
        if (!s) return 1;
        const int count = attempts;
        m17_speech_close(s);
        if (live || count < 2) return 1;
        for (fail_at = 1; fail_at <= count; ++fail_at) {
            attempts = 0;
            s = m17_speech_open(mode);
            if (s || live) {
                fprintf(stderr, "mode %d, allocation %d: open=%d, outstanding=%d\n",
                        mode, fail_at, s != NULL, live);
                return 1;
            }
        }
        printf("PASS Codec 2 %d: each of %d initialization allocations failed cleanly\n",
               mode ? 3200 : 1600, count);
    }
}
