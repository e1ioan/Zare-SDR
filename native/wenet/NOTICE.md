# Wenet native modem provenance

Source: https://github.com/projecthorus/wenet
Commit: bb97d2c0adc8ad3af5dc53babb4b9408ac3c1ce3, retrieved 2026-11-17.
Format cross-check: https://github.com/projecthorus/wenet/wiki/Modem-%26-Packet-Format-Details
The pinned code, rather than the mutable wiki, defines the implementation.

Complete unmodified source: tools/balloon/wenet-upstream-bb97d2c0.tar.gz.
PINNED.json records the archive and selected upstream/local hashes. The original
transmitter and receiver are compiled only as host test oracles. No Python,
subprocess, radio configuration, networking or uploader is part of the receiver.

## Selected files and licences

- fsk.c/h: authors Brady O'Brien and David Rowe, Copyright 2016 David Rowe;
  explicit LGPL-2.1 headers. comp.h, comp_prim.h, modem_stats.h, modem_probe.h
  and codec2_fdmdv.h retain David Rowe's LGPL-2.1 notices and individual years.
- kiss_fft.c, _kiss_fft_guts.h and accompanying kiss_fft.h/kiss_fftr.h:
  Mark Borgerding, BSD-3-Clause; original notices retained in source.
- mpdecode_core.c/h credit Matthew C. Valenti, Rohit Iyer Seshadri and David Rowe.
  phi0.c/h, H2064_516_sparse.h, wenet_scramble.h and debug_alloc.h carry no separate
  complete licence grant. They are retained under the repository's GPL-v3 licence
  (COPYING); do not relabel the entire directory LGPL. Runtime QPSK helper code in
  mpdecode_core.c is unused. LDPC matrices and scrambling values are unchanged.
- Framing/LDPC setup in wenet_modem.cpp adapts drs232_ldpc.c and wenet_ldpc.c,
  Copyright 2016 David Rowe, explicit LGPL-2.1; combined Zare source GPL-3.0-or-later.

COPYING retains upstream GPL-v3 text. COPYING.LESSER is the project's existing
complete LGPL-2.1 text. The LGPL-2.1 section 3 conversion permission permits the
combined GPL-v3 work; preserve original notices and corresponding source.
No licence-clearance claim is made beyond these inspected grants.

## Local changes

Reproduce with tools/balloon/prepare_wenet.py <pinned-upstream>/src.

- mpdecode_core: fixed, owner-supplied aligned 1 MiB arena replaces per-packet
  calloc/free. Only the pinned (2580,2064) code and ten iterations are admitted.
  Nodes are reset/rebuilt inside that arena each packet; no global allocator,
  thread-local arena or shared mutable decoder state. Signature includes workspace.
- fsk_destroy frees the leaked fft_est and runtime Hann table. The stats-allocation
  failure path also frees the Hann table.
- Highest-power-of-two scan stops without overflowing signed int. UBSan found the
  original loop's left-shift overflow during construction.
- Eye-diagram diagnostic indexing checks its lower bound. ASan found a negative
  index during clean 2 MS/s Classic reception. Invalid diagnostic positions become
  zero; the actual demodulated soft symbols are unchanged.
- Runtime matrix header omits unused upstream test vectors; arrays have local
  linkage. Scramble array is const/local. No coding/scrambling values changed.
- Wrapper caps finite LLR magnitude before upstream fixed-point phi approximation,
  rejects zero-energy/nonfinite inputs, and recomputes final LDPC parity separately
  from CRC. Like the upstream CLI, Zare accepts CRC-valid data even with incomplete
  parity convergence and counts those accepted packets as parityUnconverged.
  CRC-invalid packets are always rejected; SSDV packets undergo separate validation.

Upstream FSK already uses bounded stack scratch (DEMOD_ALLOC_STACK); Zare fixes
Nsym=48, Ts=P=10 and two tones, so scratch is small and input <= 485 samples.
KISS_FFT_USE_ALLOCA prevents temporary heap scratch; the 256-point FFT uses its
radix paths. FSK configuration/FFT/Hann and LDPC arena allocate only at construction.
Modem push/gap/FEC are tested with malloc/calloc/realloc and C++ new prohibited.
Destructor/control allocation is outside acquisition; no slot pointer is retained.
One owner thread per modem/framer is required. Constant tables are read only.
