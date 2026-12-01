# Pinned Horus runtime

Source: https://github.com/projecthorus/horusdemodlib, v0.4.0,
commit 679f6057576e5d18baaea46aa22854d47c7002dc.
The full unmodified archive and per-file hashes are in PINNED.json.

Horus API / FSK / Golay / layer 2 retain their LGPL-2.1 notices;
KISS FFT retains its BSD-3-Clause notice in kiss_fft.h. COPYING.LESSER is retained.
Zare wrapper code is GPL-3.0-or-later. No Python or network mapping loader is
included in the Android runtime. No Horus v3, RTTY, or 16-byte payload is exposed.

Local changes in upstream.patch: reusable demod input allocated at creation;
free soft bits and FSK spectrum on close; allocation-free streaming reset;
signed DSP indices and bounded eye-display indexing. Symbols are prefixed by
symbols.h to isolate this version from Wenet and other Codec2 copies.
Compile uses static Golay tables (no RUN_TIME_TABLES), stack FFT scratch and
KISS_FFT_USE_ALLOCA. Partially initialized modem and FSK buffers are released if allocation fails. Constructors allocate; push and reset do not.
