# ISM OOK / FSK sensor validation

From AndroidSDR:

```sh
python3 tools/ism/reproduce.py
ISM_JARS=/absolute/path/to/jars python3 tools/ism/run_tests.py
ISM_JARS=/absolute/path/to/jars ISM_BENCHMARK=1 python3 tools/ism/run_tests.py
ISM_JARS=/absolute/path/to/jars \
  ISM_HARNESS='core/src/test/resources/decoders/ism/nexus-1024000.cu8 1024000 4095' \
  python3 tools/ism/run_tests.py
```

reproduce needs CMake/cc and requirements-test.txt. Set CMAKE to the executable
if not on PATH. It compiles the included complete pinned rtl_433 source with
RTL/Soapy device drivers disabled, checks selected original captures, rationally
converts to actual 1.024/2.048 MHz and compares all decoded fields. It also
checks bit-level protocol vectors via the external -y path. No network/USB,
runtime adoption, APK assets or shared app files are used.

run_tests needs Java17 plus Kotlin2.1.20 compiler/test JARs; when ISM_JARS is
omitted it searches the Gradle Maven cache. Standalone JARs: Kotlin compiler-
embeddable/stdlib/script-runtime/test/test-junit 2.1.20; kotlin-reflect 1.6.10;
kotlinx-coroutines-core-jvm 1.8.0; trove4j 1.0.20200330; annotations 13.0;
JUnit 4.13.2; hamcrest-core 1.3. The runner downloads nothing and compiles only
owned ISM files plus unchanged IQ/packet contracts.

Every converted capture is streamed with both 32768- and 4095-byte reads;
outputs/timestamps must match exactly. An odd finite CU8 length is rejected.
The negative Rosenborg capture must produce no WH5 report. Normalized expected
fields and source hashes are in core/src/test/resources/decoders/ism. Native
Bresser PWM bit inversion is explicitly handled, not silently shared with the
Kotlin physical-long-pulse convention. Nexus has no checksum; repeated integrity
is explicit, even when all copies of a payload happen to be corrupted.

The raw-IQ harness streams finite CU8 of arbitrary duration, TSV measurements
to stdout and compact totals to stderr. It uses a nominal 433.920 MHz test center,
not a measured transmitter frequency. Raw .cu8 is not ASDRIQ02; renaming it does
not create an app recording. A UI importer/profile belongs to integration.

ISM_BENCHMARK repeatedly streams five real-capture-derived fixtures for about
126 source seconds, checks all expected reports and retains bounded sensor
state while discarding raw history. It also measures worker cancellation.
Host throughput/cancellation is not Pixel CPU, battery or off-air acceptance.

Project regression commands with the existing toolchain:

```sh
./gradlew --offline :core:test :app:testFullDebugUnitTest :app:testPlayDebugUnitTest :app:lintFullDebug :app:lintPlayDebug
```

## DC rejection and Auriol/Vauno regression

With the same compiler JAR directory and g++/NumPy, run the production pool
and Kotlin pulse parser together on deterministic centered OOK at 1.024/2.048
MS/s CU8 and 2.000 MS/s CS16 (with and without receiver DC):

```sh
python3 tools/ism/run_capture_pool.py --jars /absolute/path/to/jars --fixtures
python3 tools/ism/run_capture_pool.py --jars /absolute/path/to/jars --capture /private/path/ism-rsp1b.sigmf
```

`--fixtures` requires all eight optional recorded fixtures. `--capture` accepts
a continuous 433.920 MHz single-segment SigMF archive, preserving its actual rate
and encoding. It exercises the compiled native pool and decoder consumer in a
loss-free host replay, and passes copied events to the actual Kotlin parser. The
tool deliberately paces input by consumer progress; it does not qualify phone
performance or USB behavior. No capture is installed into source fixtures.
Unchanged rate/source clocks and independent expected measurement fields are
the checks for recovery.

## Weather protocol expansion / 868 MHz

Compile the pinned rtl_433 oracle as above and obtain a local
rtl_433_tests Git checkout containing the commit recorded in
`weather-expansion-fixtures.json`. Run:

```sh
python3 tools/ism/run_weather_expansion.py \
  --jars /absolute/path/to/jars \
  --oracle /absolute/path/to/pinned/rtl_433 \
  --fixture-repo /absolute/path/to/rtl_433_tests
python3 tools/ism/make_weather_phone_clip.py /absolute/path/to/ISM-868-phone.zip
```

The first command verifies exact original file hashes, obtains the independent
expected measurements at recorded sample rate, resamples IQ to actual supported
input rates, and exercises the production native pool and Kotlin pulse parser.
All distinct observed field sets must match; repeated identical packets are
subject to the existing half-second receiver deduplication rule. Temperature,
humidity, battery, wind, rain and pressure are compared when present, with SI
unit conversion. Additional 2.048 MS/s CU8 and 2.000 MS/s CS16 cases and two
chunk sizes check the shared path and sample timestamps. The public recordings
remain test-only, not redistributed. A missing required fixture is a failure.

The 868 clip generator creates an owned synthetic WH1080 ASDRIQ02 file; unzip
and import into the phone's IQ library, select ISM replay, confirm the values
listed in its README. In live reception choose Settings → Receive ISM sensors
· 868.300 MHz (or the 433.920 MHz action). Manual narrow-channel tune is
allowed. Retune, stop, replay EOF and replay/live transitions must not mix
bands, and unknown fields must not refresh previous values. This generated
weather clip exercises OOK.

## FSK weather sensors / ignored meter traffic

```sh
python3 tools/ism/run_fsk_expansion.py \
  --jars /absolute/path/to/jars \
  --oracle /absolute/path/to/pinned/rtl_433 \
  --fixture-repo /absolute/path/to/rtl_433_tests
```

The manifest pins eight weather-sensor and five Wireless M-Bus original RF
captures. The oracle confirms weather measurements and the presence of valid
meter frames at the original sample rates. Zare replays true resampled IQ through
the actual native CF32 lease/FSK demodulator and Kotlin parser. Weather fields
must agree, while every meter recording must produce zero reports. The same
test compares irregular 257-complex-sample chunks, selected 2.000 MS/s CS16 and
2.048 MS/s CU8 cases, a noise control, and synthetic overlapping adjacent meter
traffic while receiving a weather sensor. The core suite checks weather integrity,
truncation, ignored valid C/T meter stimuli, EOF, gaps, channel identity and filters.

To replay a private CS16 2.000 MS/s 868.300 MHz recording on the host, use the
`ism_capture_pool.cpp` / `IsmCapturePool.kt` harnesses built as above, passing the
raw sample file and actual tuner bandwidth (Hz):

```
replay recording.sigmf-data 2000000 cs16 batches 16384 868300000 1536000
java -cp '<compiled classes>:<jars>' dev.carpathian.sdr.core.decoders.ism.IsmCapturePoolKt batches 2000000 868300000
```

Do not redistribute private capture output or the capture. On phone replay the
original meter-heavy SigMF at its recorded center/rate, verify zero meter reports,
pool and reader CPU budget, zero unexpected drops, retune and natural EOF. From either
Sensors or Packets use a row's menu to show only/hide that device, then switch back
to All sensors; the underlying collection and all-retained export are unchanged.
Phone performance and integrated Android UI acceptance are separate from host
validation.

## Optional frozen-reference comparison

With JDK17, g++ and the populated Gradle compiler cache, run
`JAVA_HOME=/path/to/jdk17 python3 tools/ism/run_native_tests.py`.
First fetch the optional captures as documented in BUILDING.md. The harness
compares frozen 0.36.3 with both sparse frontends and native timed events; host
benchmarks are not phone performance evidence. Generate an owned synthetic phone
clip with `python3 tools/ism/make_phone_clip.py /path/to/test-clip.zip`; set
`ISM_PHONE_CLIP` to that ZIP to include it in the comparison. No captures are
copied by this generator. Never add clips or comparison code to APK assets.
