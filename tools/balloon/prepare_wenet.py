#!/usr/bin/env python3
"""Reproduce bounded-memory changes from the pinned upstream src directory."""
from pathlib import Path
import sys
src=Path(sys.argv[1]); dst=Path(__file__).resolve().parents[2]/'native/wenet/vendor'
s=(src/'mpdecode_core.c').read_text()
s=s.replace('#include "debug_alloc.h"', '''#include <stddef.h>
#include <string.h>
/* Zare: fixed owner-supplied workspace. Only the pinned Wenet code is allowed. */
struct zare_arena { unsigned char *data; size_t used, size; };
static void *zare_calloc(struct zare_arena *arena, size_t n, size_t size) {
    const size_t alignment = _Alignof(max_align_t);
    size_t start = (arena->used + alignment - 1) / alignment * alignment;
    if (n && size > (arena->size - start) / n) return NULL;
    void *result = arena->data + start;
    memset(result, 0, n * size); arena->used = start + n * size;
    return result;
}
#define CALLOC(n, s) zare_calloc(arena, (n), (s))
#define FREE(p) ((void)0)''')
s=s.replace('float  *input)\n{','float  *input, struct zare_arena *arena)\n{')
s=s.replace('int *parityCheckCount) {\n    int         max_iter', '''int *parityCheckCount, void *workspace, size_t workspace_bytes) {
    if (!workspace || workspace_bytes < 1024*1024 || ldpc->CodeLength != 2580 ||
        ldpc->NumberParityBits != 516 || ldpc->NumberRowsHcols != 2064 ||
        ldpc->max_row_weight != 12 || ldpc->max_col_weight != 3 ||
        ldpc->max_iter != 10 || ldpc->dec_type != 0) return -1;
    struct zare_arena arena_value = {workspace, 0, workspace_bytes};
    struct zare_arena *arena = &arena_value;
    *parityCheckCount = 0;
    int         max_iter''')
s=s.replace('max_col_weight, dec_type, input);','max_col_weight, dec_type, input, arena);')
(dst/'mpdecode_core.c').write_text(s)
s=(src/'mpdecode_core.h').read_text().replace('#include <stdint.h>','#include <stdint.h>\n#include <stddef.h>').replace('int *parityCheckCount);','int *parityCheckCount, void *workspace, size_t workspace_bytes);')
(dst/'mpdecode_core.h').write_text(s)
s=(src/'fsk.c').read_text().replace('void fsk_destroy(struct FSK *fsk){','void fsk_destroy(struct FSK *fsk){\n    if (!fsk) return;\n    free(fsk->fft_est);\n    free(fsk->hann_table);')
# Existing failure branches miss the already-allocated Hann table.
s=s.replace('if(fsk->stats == NULL){', 'if(fsk->stats == NULL){\n        free(fsk->hann_table);')
s=s.replace('for(i=1; i; i<<=1)', 'for(i=1; i>0 && i<=fsk->N; i=(i>fsk->N/2)?0:i*2)')
s=s.replace('fsk->stats->rx_eye[i*M+m][j] = cabsolute(f_int[m][ind]);', 'fsk->stats->rx_eye[i*M+m][j] = (ind >= 0 && ind < (nsym+1)*P) ? cabsolute(f_int[m][ind]) : 0;')
(dst/'fsk.c').write_text(s)
# Preserve code tables, omit upstream test vector arrays from runtime footprint.
s=(src/'H2064_516_sparse.h').read_text(); end=s.index('};',s.index('uint16_t H_cols'))+2
s=s[:end]+'\n';s=s.replace('uint16_t H_', 'static uint16_t H_')
(dst/'H2064_516_sparse.h').write_text(s)
s=(src/'wenet_scramble.h').read_text().replace('double scramble_code[]','static const double scramble_code[]');(dst/'wenet_scramble.h').write_text(s)
