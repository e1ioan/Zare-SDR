# Common half-rate speech recovery

`ambe_half_rate.cpp` implements channel framing and error correction only:
the nine on-air bytes in DSDcc DMR order (also YSF V/D1), MSB first, become
49 information bits in seven bytes. The low seven bits of byte 6 are zero.
No codec, privacy primitive, key selection or speech synthesis dependency.
The returned information may still be encrypted. DMR must pass it through
its protocol and key gates before constructing a codec speech unit.

## References and provenance

- DSDcc, Edouard Griffiths, pinned commit
  `f27b32d2df131ae3a376fe72d3fb880ae1f9ede1`, GPL-3.0-only as recorded in
  Zare. `dmr.cpp` (`DSDDMR::rW/rX/rY/rZ`) describes the interleave and
  `fec.cpp` (`Golay_23_12::m_G`) the systematic code orientation.
  [Pinned source](https://github.com/f4exb/dsdcc/tree/f27b32d2df131ae3a376fe72d3fb880ae1f9ede1)
- JMBE, Denny Sheirer, pinned commit
  `4d648590a9ff8982400820abcb7af166cc151bbc`, GPL-3.0-or-later.
  `codec/src/main/java/jmbe/codec/ambe/AMBEFrame.java` documents C0–C3
  framing and the 16-bit pseudo-random modulation of C1 (algorithms 52–54).
  `codec/src/main/java/jmbe/edac/Golay24.java` documents the polynomial
  0xC75. [Pinned source](https://github.com/DSheirer/jmbe/tree/4d648590a9ff8982400820abcb7af166cc151bbc)

Zare's implementation expresses the interleave as a four-column transpose.
It calculates the Golay syndrome from polynomial division and generates the
perfect-code error-pattern table at compile time. It then derives the
whitening mask from the corrected C0 information and decodes C1.
No recovery source or tables from mbelib are included or linked in this
target. The build-235 reference corrects only the 23-bit part of C0 and counts
corrected information bits, excluding check-bit changes. We intentionally
preserve that convention, including for damaged words.

The fixed synthetic vectors in `tools/dmr/half_rate_vectors.tsv` have columns
`air9_hex packed49_hex first_count total_count`. The first 11 were evaluated
using the unmodified build-235 oracle; the final four are independently
encoded synthetic information words using the pinned host-only MMDVMHost
encoder from `tools/dmr/generate_aes_fixture.cpp`, including the brief's
`81 80 00 00 00 00 80` packing example. All are checked against the
build-235 oracle. The test also checks every combination of up to three
bit changes of a fixed air word and 100,000 deterministic random air words.
The test-only mbelib and MMDVMHost checks are separate from the production
target. No original radio speech or resulting PCM is redistributed.

## Integration

The CMake target `zare_ambe_half_rate` owns `ambe_half_rate.cpp`.
Add `native/common` as a subdirectory once or use the existing target if
DMR already created it. The API is
`zare::speech::recoverAmbeHalfRate(const std::array<uint8_t,9>&)`,
returning `HalfRate::bits` and `HalfRate::quality`.
The result's erasure flag is false: speech erasure recognition is a
protocol decision after any required decryption.

`speech_unit.h` declares the shared native v1 profile/quality/unit/outcome
types. For AMBE the first seven bytes of `Unit::bits` carry data and the
last four are zero. IMBE uses eleven bytes. The caller owns opaque tokens,
ordered ordinals and lifecycle. These are host-side types; do not use their
C++ object representation as an IPC parcel layout.
