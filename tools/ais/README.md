# AIS verification

AIS uses a common normalized native channelizer for the pool route and raw
CU8 adapter. CU8, CS16 and CF32 share the FM and coherent MSK hypotheses.
The coherent search retains complex phase and accepts strict HDLC/FCS only;
it does not repair bits. Native and Kotlin recovery-transfer ABI V2 must be
rebuilt together (libsdr_ais and libsdr_dsp). Plugin ABI remains unchanged.
Finite replay EOF drains pending real samples before End. Cancellation/retune
discard pending recovery. Raw adapter callers drain finishRecovery() before finish().

## Run existing portable tests (no Android or signing)

```sh
gradle :core:jar :core:compileAisHost
python3 tools/ais/run_portable_tests.py
```

Needs Java17 and cached Kotlin2.1.20/JUnit4.13.2/Hamcrest1.3 JARs. Set JAVA_HOME;
use KOTLIN_COMPILER_CP and AIS_TEST_CP if your Maven/Gradle cache is elsewhere.
The legacy script name now tests the unified native implementation: it compiles
JNI, owned Kotlin and the offline harness in a temporary folder. It uses core.jar
and cached dependencies; no dependencies are downloaded. It runs 33 JUnit tests
plus streamed regular/odd-read and malformed-EOF checks.
Record actual test results; this recipe alone is not evidence of a pass.

The harness streams arbitrary-length CU8 files (not limited by the Android
five-second recorder), preserves odd read boundaries, rejects a partial I,Q pair
at EOF, and prints at most256 NDJSON packet samples plus final counts. Position
and raw validated hex are exported together with true rate/source ticks. Imported
unknown UTC is null. No wall-clock timestamps/phone speaker clocks fabricated.

## Rebuild independent oracle and fixture expectations

Install the declared test-only Python dependencies from requirements-test.txt,
then provide CMake and a C++ compiler:

```sh
python3 tools/ais/reproduce.py
```

That verifies every bundled source archive hash BEFORE extraction/execution,
builds a file-only AIS-catcher with optional hardware/network-service libraries
and web viewer disabled, loads the exact gr-ais framing helpers and regenerates
pyais expectations and synthetic CU8. It then REQUIRES AIS-catcher to recover the
exact channel/payload set for all five capture variants. No radio/USB/network
feed is opened. A temporary build folder is deleted on return. CMAKE_BIN may
point to an installed executable; no ephemeral proxy or remote installer used.

Fixture files:
- dual-1024000.cu8 / dual-2048000.cu8: simultaneous channelsA/B,18 frames each.
- impaired-1024000.cu8:18 frames,350Hz carrier offset,150ppm sample-clock error,
  AWGN, A amplitude0.24/B0.055 (different channel strengths).
- only-A-1024000.cu8 / only-B-1024000.cu8:9 frames each, independent channel check.
- messages.json / expected-wire.tsv / expected-nmea.tsv: independent encoder
  fields, exact radio octets/FCS and armored export expectations.
- parser-vectors.json/.tsv: unknown/zero/saturated values, ETA and auxiliary MMSI.
- *.oracle.jsonl: independent IQ decoder fields/NMEA, with execution wall-clock
  fields removed because they are not source UTC.
- PROVENANCE.json: formats/rates/center, unknown UTC, all fixture hashes/sizes.

Generated file duration1.25seconds includes transmitter-filter tails and quiet
intervals. This is actual synthesized source time; the decoder never appends
samples at EOF. Non-octet variants and unsupported protocols are not magically
made supported by these examples. No off-air recording/phone acceptance claim.

## Project checks

With existing toolchain and original debug signing key:

```sh
python3 tools/run_android_build.py --offline \
 :core:test :app:testFullDebugUnitTest :app:testPlayDebugUnitTest
```

Do not generate a replacement key or distribute an APK from this decoder session.
Without the key, use portable tests; direct Gradle core/unit/lint tasks can still
run with JDK/SDK configured, without APK packaging. Integration owns app release.

## Coherent recovery and pool checks

```sh
python3 tools/ais/make_recovery_fixtures.py
python3 tools/ais/run_pool_tests.py
python3 tools/ais/run_pool_tests.py --recovery
python3 tools/ais/run_pool_tests.py --live /path/to/private/recording.sigmf-data
bash tools/ais/run_recovery_formats.sh
bash tools/ais/run_pool_lifetime.sh allocations
ASAN_OPTIONS=detect_leaks=0 bash tools/ais/run_pool_lifetime.sh asan
```

Recovery fixtures contain four generated weak GMSK messages, carrier offsets
−1350 to +1450 Hz and seeded noise. The negative copy has unchanged FCS after
a payload bit flip. Provenance and exact wire bytes accompany the fixtures.
No private off-air IQ is included. --live defaults to the 1.024 MS/s, 162 MHz
configuration used in the investigated capture and compares the paced pool
with the raw adapter. It is a host replay, not phone acceptance.

Native recovery owns fixed buffers and a bounded transfer of eight frames.
Overflow is reported as an output discontinuity, never silent packet truncation.
The frozen pre-optimization DSP comparison uses a test-only JNI shim for ABI V2;
its DSP body is unchanged. No legacy CU8 runtime implementation is retained.

The recovery-format check attenuates the weak fixture by 1, 16 and 256,
checking exact wire sets through the CS16 pool and normalized CF32 consumer seam,
including finite EOF and a source index above 2^40. It does not claim a CF32
source backend: the current producer API exposes CU8/CS16, while consumers see CF32.
