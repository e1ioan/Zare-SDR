# SSDV provenance and local changes

Upstream: https://codeberg.org/fsphil/ssdv
Pinned commit: d1ceda81b69f88741396f3e052b50c8ae40efb76
Retrieved 2026-11-17 through git; not the archived GitHub redirect stub.

Selected runtime files: vendor/ssdv.c, ssdv.h, rs8.c, rs8.h and COPYING.
ssdv.c/h: Copyright 2011–2016 Philip Heron; GPL-3.0-or-later, explicitly
stated by their headers. COPYING contains GPL version 3.
rs8.c: Copyright 2003 Phil Karn; rs8.h: Copyright 2004 Phil Karn; modified
by Philip Heron. Their retained headers grant LGPL without specifying a
version. Do not label these headers as an explicit LGPL-2.1-only grant.
The retained LGPL grant and GPL-3.0-or-later SSDV component are compatible
with Zare's GPL-3.0-or-later distribution. No additional dependency is linked.

The complete unmodified pinned source is retained for independent host tests in
../../tools/balloon/ssdv-upstream-d1ceda81.tar.gz, including all notices and
COPYING. The reference CLI is test-only, never an Android subprocess.

Local changes to ssdv.c/h:
- Include stddef.h so the public header declares size_t independently.
- Avoid subtracting null output pointers on initial buffer assignment; reject
  a replacement output buffer smaller than already-written data.
- Add sticky decoder output failure, stop feeding on exhausted output, and
  report failure at JPEG finalization. Prevent further bit accumulation after
  exhaustion; retain upstream encoder behavior.
- Use unsigned 32-bit operands for CRC/callsign high-byte shifts.
- ZARE_SSDV_QUIET suppresses upstream diagnostic fprintf in runtime builds.
rs8.c/h and COPYING are unchanged. The test oracle uses no local changes.

Allocation/thread audit: upstream decoder has no malloc/realloc calls. State
and tables belong to ssdv_t or are immutable constants. The apparent static
strbits buffer is in commented-out code. Each reconstruction creates a fresh
state and fixed-budget output buffer. Do not memcpy live ssdv_t: internal
pointers reference its own table arrays. SsdvAssembler has single-worker
ownership and no internal synchronization. Concurrent calls on one instance
are unsupported. No file IO or callback occurs in this component.
