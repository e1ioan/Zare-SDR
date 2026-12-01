# Portable RS41 validation tools

From AndroidSDR:

```sh
python3 tools/rs41/reproduce.py
RS41_JARS=/absolute/path/to/jars python3 tools/rs41/run_tests.py
RS41_JARS=/absolute/path/to/jars RS41_BENCHMARK=1 python3 tools/rs41/run_tests.py
RS41_JARS=/absolute/path/to/jars \
  RS41_HARNESS='iq core/src/test/resources/decoders/rs41/impaired-1024000.cu8 1024000 4095' \
  python3 tools/rs41/run_tests.py
RS41_JARS=/absolute/path/to/jars \
  RS41_HARNESS='wav core/src/test/resources/decoders/rs41/real-rs41pre_20150802.wav' \
  python3 tools/rs41/run_tests.py
```

reproduce requires cc plus the pinned NumPy/SciPy in requirements-test.txt. It
extracts the complete included reference source to a temporary directory,
compiles the C oracle and independent RS encoder, reproduces external protocol
variants, original-sample recording crops, supplemental IQ and expected fields.
It writes hashes/provenance. No network, USB, app source edits or APK packaging.

run_tests requires a Java17 runtime and Kotlin2.1.20 compiler/test JARs. If
RS41_JARS is omitted it searches the Gradle Maven cache. Explicit standalone
JARs: kotlin-compiler-embeddable, stdlib, script-runtime, test/test-junit 2.1.20;
kotlin-reflect 1.6.10; kotlinx-coroutines-core-jvm 1.8.0; trove4j 1.0.20200330;
annotations 13.0; JUnit 4.13.2; hamcrest-core 1.3. No downloads by the runner.

The focused runner compiles only the owned RS41 package and unchanged shared
IQ/packet contracts. It also verifies three streamed IQ files with 32768/4095-
byte reads and rejects an odd finite CU8 byte count. WAV harness supports bounded
mono PCM8/PCM16 RIFF, validates format/chunk bounds before samples and preserves
the original file rate. It outputs decoded fields as TSV, compact totals to
stderr. No phone speaker clock. Arbitrarily long files are streamed; these raw
CU8 inputs are not app ASDRIQ02 files and cannot be renamed into recordings.

RS41_BENCHMARK runs 60 consecutive repetitions of the impaired fixture, retaining
bounded sonde state and discarding raw history. It checks every expected frame
and reports original source duration, host duration and cache population. This
is a synthetic host throughput test, not a phone/off-air/battery benchmark.

Published reference frame 2 already contains two erroneous parity bytes. The
Kotlin decoder repairs exactly offsets 34 and 52. Correction counts/received
and corrected wire bytes are separate. A locally generated loopback is not used
as conformance evidence. Real audio expectations come from the external oracle;
the first 12-second recording yields 11/12 Kotlin versus 12/12 reference frames,
the second 12/12 for both. All recovered fields match within printed precision.
One missed weak header remains an explicit sensitivity limitation.

The oracle does not directly process the synthetic CU8 in the main reproduction:
an independent SciPy rational frontend converts IQ to 48 kHz FM discriminator
samples before rs41mod. This avoids sharing runtime DSP/framing logic while
preserving actual input rates. Zare directly processes original CU8 at both SDR
rates. Exact raw-IQ hardware sensitivity is still a later physical acceptance gate.

Normal project checks, when the existing toolchain is available:

```sh
./gradlew --offline :core:test :app:testFullDebugUnitTest :app:testPlayDebugUnitTest :app:lintFullDebug :app:lintPlayDebug
```

## Native RS41 verification

With JDK17, g++ and the populated Gradle Kotlin compiler cache:
`JAVA_HOME=/path/to/jdk17 python3 tools/rs41/run_native_tests.py`.
The runner builds JNI in a temporary directory and compares the frozen reference engine, portable extraction and native frontend. Host timing is not phone timing.
`python3 tools/rs41/make_phone_clip.py /path/to/test-clip.zip` wraps the existing
impaired IQ fixture for phone import; keep it out of APK assets.
