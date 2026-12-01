# Unified ADS-B validation

The runtime has one normalized native detector. Pooled CU8, CS16 and host-seam CF32 share the same DC/magnitude implementation and pulse-recovery scanner. The v4 raw-CU8 plugin adapter uses that same conversion and DSP. No legacy CU8 processing selection or magnitude LUT remains.

With JDK17, a C++17 compiler and the existing Gradle dependency cache, run from the project root:

```sh
./gradlew :core:jar :core:test --tests 'dev.carpathian.sdr.core.decoders.adsb.*'
JAVA_HOME=/path/to/jdk17 python3 tools/adsb/run_tests.py
JAVA_HOME=/path/to/jdk17 python3 tools/adsb/run_native_tests.py
JAVA_HOME=/path/to/jdk17 python3 tools/adsb/run_pool_tests.py
bash tools/adsb/run_pool_lifetime.sh plain
ASAN_OPTIONS=detect_leaks=0 bash tools/adsb/run_pool_lifetime.sh asan
bash tools/adsb/run_pool_lifetime.sh tsan
bash tools/adsb/run_pool_lifetime.sh allocations
```

Core tests compile a host JNI library through `compileAdsbHost`. Set CXX to the compiler executable when needed. Standalone runners use the cached Kotlin 2.1.20/compiler/JUnit dependencies and JDK17. `run_tests.py` supports ADSB_JARS for a supplied jar directory and ADSB_HARNESS for streamed file decoding. It builds the same native scanner and tests ordinary/odd-byte read sizes and malformed finite EOF. `run_native_tests.py` checks the fixed unified frame/clock/counter results, source-clock origins, raw worker draining, stale publication and callback exceptions. The obsolete frozen-legacy comparison/export mode is retired.

`run_pool_tests.py` requires `:core:jar` first. It checks the owned pool route, parser/history/target reduction, amplitude sweep, pulse smearing with DC, noise, gaps, retune, disable, stop, queue overflow and short/truncated EOF. `unified-pool-goldens.tsv` is the fixed normalized-path expectation. Both actual 2.000 and 2.048 MS/s are exercised without relabeling source clocks. CF32 currently uses a host-only native-consumer seam, while WP1 ingests CU8 and CS16.

## 5.120 MS/s acquisition at 1090 MHz

The pool accepts centered, compatible live or recorded CU8 and CS16. The ADS-B worker converts
normalized complex samples at 2/5 before DC removal and envelope detection. Its two-phase,
97-tap Blackman FIR has a 900 kHz cutoff and 48 input samples of group delay. The scanner
uses 2.048 MS/s. Identity processing at 2.000 and 2.048 MS/s uses the original scanner clocks.
Raw recording, spectrum, source stamps and the acquisition fence use the selected input rate.

The clock of each continuous segment starts at its first input index. After rejecting pre-origin
FIR outputs, scanner cell `j` has a left edge at `1/4 + 5*j/2` original sample intervals.
Frame stamps round the preamble down and the exclusive end up, then use the last observed sample.
At natural EOF the ADS-B worker's remaining in-record cells use the observed part of their FIR
support, normalized for unity DC gain. The final partial cell uses the last measured input when
its nominal center would lie later. Within three scanner samples of EOF, the scanner refines
burst timing on a 1/16-tick grid using the half-cell contrast of the sliced payload. This fit
excludes the last 12 bits, whose filter support can end at the recording boundary. The original
exclusive fence gates the resulting last-sample stamp before protocol admission. A gap or cancellation discards that state. Each report uses the UTC mapping at its
observed source sample, when available. Live input has no inferred UTC.

After `:core:jar`, use JDK 17, the existing Kotlin cache and Python with NumPy/SciPy:

```sh
python3 tools/adsb/run_pool_tests.py --wide
python3 tools/adsb/run_pool_tests.py --replay /path/to/operator.sigmf
```

The wide harness tests known frames, pulse phase, weak and noise-only scenes against the
pinned dump1090 oracle, all 16 USB block widths, discontinuities, final short and long
frames, cancellation, full-rate SigMF capture/replay and a 15 s paced run with spectrum/VFO.
The production RSP capability table governs acquisition eligibility. Wide live reception requires per-board RF verification.

## Optional recorded RF regressions

```sh
ADSB_CAPTURE_DATA=/absolute/path/to/recording.sigmf-data \
ADSB_NOOELEC_DATA=/absolute/path/to/nooelec.cu8 \
  JAVA_HOME=/path/to/jdk17 python3 tools/adsb/run_pool_tests.py
```

The RSP file is the 120,000,000-byte CS16_LE payload extracted from a separately supplied SigMF archive. SHA-256 is `5fcdf30dc84bcaee288a4562c3469a431cbb7293ef402e91181a117e9753d89d`. It is 15 seconds at 2.000 MS/s, center 1090 MHz, from a real RF recording. Expected results are 50 validated Mode S messages, 27 DF17 and nine positions. The runner also tests its explicit CU8 quantization, expecting 38 Mode S messages, 20 DF17 and six positions.

The Nooelec input is the 61,440,000-byte CU8 payload after removing the 67-byte ASDRIQ02 header from a separately supplied ASDRIQ02 file. It contains 15 seconds at 2.048 MS/s and 1090 MHz. Expected results are 50 Mode S messages, 18 DF17 and four positions. The two recorded TSV files pin ordered packet bytes, parity, typed reports and original source sample clocks. Regular and irregular source blocks must match.

These recordings are supplied separately by the operator. They are real RF. The four existing main CU8 fixtures and the generated amplitude/pulse-smearing scenes are synthetic. The independent dump1090 reference uses exact 2 MHz, with 125/128 conversion for its 2.048 MHz oracle input only. Its documented stress result remains 2/5 while Zare recovers 5/5 at the original rate. CRC correction is disabled in that oracle. Provenance, licenses and fixed oracle outputs remain under this directory and core test resources.

Generate the existing synthetic phone reference with `python3 tools/adsb/make_phone_clip.py /tmp/adsb-phone.zip`. Unified reception should yield five frames, four aircraft, KLM1023 and the published example 40621D position at 38000 ft. The retirement and current ABI are documented below. Phone acceptance remains separate from host replay. Keep recordings, oracle tooling, compiler jars and generated libraries outside APK assets.


# Native ADS-B input contract

There is one normalized detector for CU8, CS16 and CF32. The independent dump1090 oracle and its license remain test tooling.

The versioned raw-IQ plugin contract remains usable. Its CU8 bytes go through the same WP1 CU8 normalization routine and the same DC/magnitude class used by the pool, followed by the same normalized scanner and Kotlin parser. The raw adapter transfers fixed stack chunks, with no native per-block heap allocation. Pooled inputs are already normalized and DC-corrected before reaching that scanner. A switch between raw and owned-magnitude entry points resets the detector and parser continuity.

CU8's 256 input-normalization levels remain in the generic pool converter. They are the ordinary byte-to-Float mapping. The retired 16,384-entry magnitude LUT and signed-byte symmetry fold are absent from runtime.

## Build and ABI

Rebuild the app, core and both native libraries together.

- AdsbPoolNative.attach is now `(JIJI)J`. LUT and fallback arguments are removed.
- NativeAdsbFrontend.create uses `(IJJ)J` for the source rate, source origin and first scanner index.
- NativeAdsbFrontend.processNative still accepts raw CU8 for the v4 plugin adapter, but uses unified normalized DSP.
- AdsbIqEngine.processMagnitudes takes the owned DoubleArray, complex count, first source index and IqClock. The legacy-unit Boolean is removed.
- The pool reader returns –1 for empty and zero for a consumed input block with no scanner output. Its nine longs carry epoch, generation, center, source rate, original first/exclusive through, format, scanner first and original FIR origin. Stats contain 16 longs, with the queue high-water mark in the last slot.

Core decoder unit tests now exercise the production JNI scanner. The core test task builds a host sdr_adsb library using JDK17 headers and a C++17 compiler. Set CXX when the compiler executable is not g++ (clang++ by default on macOS). Android builds do not depend on this host test library. Host JNI builds have been validated on Linux. Other hosts need a compatible compiler and JDK headers.

## Acceptance

Unified synthetic, protocol, source lifecycle and recorded RF checks remain authoritative. The recorded Nooelec clip must give 50 validated Mode S messages, 18 CRC-good DF17 messages and four position updates. The RSP clip must give 50 Mode S messages, 27 DF17 and nine positions. Regular and irregular block splits must match fixed expected frame bytes, fields and original sample clocks.

The on-phone unified replay and sustained live checks remain pending, but deletion is now authorized and completed. Normal diagnostics report processing=unified. There is no runtime legacy fallback.


## Interpolated envelope recovery

After ordinary demodulation and the existing phase recovery fail, the shared scanner
can interpolate the measured normalized envelope with a fixed twelve-tap Lanczos
plan and try a bounded bank of sampling/phase-equalization hypotheses. Plans are
created once outside scanning; no IQ-format branch or CRC bit correction is added.
The retry waits six source samples so ordinary acquisition keeps priority and its
existing accepted sample stamps. All interpolation taps must lie inside real input;
EOF does not append invented samples. New hypotheses exclude DF11, whose existing
interrogator-parity policy remains unchanged. The original parser still decides
CRC/AP acceptance, trusted addresses, frame skipping and publication.

Four-pulse/quiet-slot checks and the uncapped adaptive background estimate gate
this extra work. Sustained Gaussian noise must not flood candidate callbacks.
Candidate/counter expectations change; existing fixture packet bytes, original
sample stamps and typed reports stay unchanged in unified-pool-goldens.tsv.

Regenerate the owned synthetic channel fixtures with:

```sh
python3 tools/adsb/make_interpolation_fixtures.py
```

`AdsbInterpolationTest` tests both rates, irregular blocks, nonzero source origins,
invalid CRC, truncated EOF and sustained noise. `run_pool_tests.py` also runs the
new generated scenes through pooled CU8/CS16 and the normalized CF32 host seam.
These fixtures contain published example messages and generated IQ, with provenance
under core/src/test/resources/decoders/adsb/interpolation; no operator RF is bundled.

The separately supplied ads-b-live-test capture (Zare .91, CU8, 30 seconds at
2.048 MS/s) yields 221 validated Mode S frames, 108 DF17 and 37 resolved positions
for 4CA80D / RYR5UT after this change, versus 190 / 89 / 29 before. All original
190 packets and their sample stamps are retained. All seven independently confirmed
misses are recovered. This is host qualification; phone replay and sustained live
CPU acceptance remain required. The older optional Nooelec/RSP recordings were
unavailable for this increment; their archived RF expectations were not rewritten.
