# D-STAR DV receiver and verification

## Receiver behavior

- Select **D-STAR DV** under Digital voice, or from an IQ recording’s **Decode with** menu. Activation uses the normal NFM selection and one bounded, service-owned pool consumer. It works on the selected RF channel on simplex and repeater/hotspot transmissions. Volume and analog squelch do not feed the modem.
- Decoder eligibility uses the same rate-conversion feasibility calculation as M17/YSF. D-STAR needs a 4.5 kHz guard on either side of the selected RF frequency. The signal fits if `abs(channelHz - centerHz) + 4500 <= min(sampleRate, usableBandwidthHz)/2`. The normal receiver VFO and fixed-replay constraints also apply. No device or amateur band allowlist is added.
- Standard source rates exercised, in MS/s, were 0.250, 1.024, 1.536, 1.800, 2.000, 2.048, 2.400, 2.560, 3.200, 5.120, 6.144 and 8.192. The channelizer translates IQ, filters it and emits a 48 kHz quadrature discriminator. The GMSK slicer measures discriminator polarity and residual offset. Its symbol clock starts at ten samples per bit and tracks transitions.
- The initial 660 coded bits pass through PN descrambling, deinterleaving, a four-state terminated soft Viterbi decoder and the reflected CCITT PFCS over the first 39 bytes. A slow-data header goes through the same 41-byte validator. Both paths keep the wire-order flags, RPT2, RPT1, YOUR, MY and four-character suffix. Signal ID shares the symbol and frame verifier. Sync alone can produce a sync indication. A valid initial or repeated header establishes a call and enables speech. A repeated header matching the current identity keeps the same history entry.
- Twenty-millisecond frames carry 72 speech bits and 24 slow-data bits. The 21-frame cycle supports late entry, bounded slip correction, a 48-bit EOT and loss after two missed sync slots. An unaligned unit produces an erasure. A gap/seek/new source invalidates the old epoch. Natural EOF drains complete accepted output once. Sample indices refer to the source IQ clock. Recorded UTC stays separate from GNSS time.
- Text publishes after four ordered five-character pieces. It has no checksum. Duplicate text for one call is suppressed. GPS-A requires the ASCII CRC (including the terminating CR) and an APRS source matching MY. Legacy GGA and RMC require the sentence checksum, a valid fix, and coordinates in range. Only verified positions feed the shared bounded target history.
- Full synthesizes AMBE 3600×2400 locally. Play recovers the 49 parameters and uses voice profile 4 when the trusted plugin reports API 2. An API 1 plugin can still serve DMR and YSF. For D-STAR it produces an update notice. With no plugin, calls, messages and positions work. M17 still uses its independent Codec2 library.

## Implementation paths

| Area | Files |
| --- | --- |
| Native RF, speech recovery and Full synthesis | `native/dstar/{header,stream,symbols,modem,speech,codec}.h`, `native/dstar/{codec,codec_jni}.cpp`, `app/src/main/cpp/dstar_pool_route_jni.cpp`, receiver CMake |
| Codec distributions | `native/common/speech_unit.h`, `native/dmr/codec/CMakeLists.txt`, the two pinned `ambe3600x2400` vendor files, Voice AIDL, service, native JNI, CMake, app provider binding |
| Metadata and map | Core `DstarData.kt`, `ReceivedTarget.kt`, `DecoderEligibility.kt`, `Channel.kt` |
| Receiver and workspace | App `DstarPoolRoute.kt`, `DstarReader.kt`, `DstarRuntime.kt`, `DstarSpeech.kt`, `DstarWorkspace.kt`; registrations in selection, presets, recording, scanning, backup, session, stream, audio worker, service and digital-voice workspace |
| Identification | Native `signal_id/air_sync.h` and `jni.cpp`, Kotlin `SignalProbe.kt`, `SignalIdReader.kt`, decoder activation and dialog |
| Verification | `tools/dstar/`, existing voice and M17 distribution checks, focused core and app tests. File-level upstream sources, licenses and hashes are in `THIRD_PARTY.md`. |

## Host verification

Use Linux, JDK 17, Kotlin 2.1.20, an Android 36 SDK, C/C++17, Python 3 and the Gradle/NDK versions in `BUILDING.md`. These examples write outside the source tree. The checkout paths under `REF` hold the exact revisions in `THIRD_PARTY.md`. The upstream sources and off-air recordings are host inputs.

```sh
ROOT=$PWD
OUT=$(mktemp -d)
REF=/path/to/reference/checkouts
python3 tools/dstar/fixtures.py "$REF/MMDVMHost" "$REF/MMDVM" "$OUT/mmdvm.bin"
cmp "$OUT/mmdvm.bin" tools/dstar/mmdvm.bin
cmp "$OUT/mmdvm-bad.bin" tools/dstar/mmdvm-bad.bin
c++ -std=c++17 -O2 -pthread tools/dstar/modem_test.cpp -o "$OUT/modem"
python3 tools/dstar/matrix.py "$OUT/modem"
"$OUT/modem" tools/dstar/mmdvm.bin checks tools/dstar/mmdvm-bad.bin "$OUT"
python3 tools/dstar/check_field.py "$REF/dsdcc"
python3 tools/dstar/check_speech.py "$REF/dsdcc" "$REF/mbelib" "$REF/ircDDBGateway"
bash tools/voice/run_codec_contract.sh "$OUT/contract"

./gradlew :core:jar :core:test --tests '*DstarDataTest' --tests '*YsfTest' --tests '*M17EligibilityTest'
# KOTLIN_HOME points to the Kotlin distribution. GSON_JAR is Gson 2.13.1.
export CORE_CP="$ROOT/core/build/libs/core.jar:$GSON_JAR"
bash tools/dstar/replay_host.sh "$OUT/replay"
./gradlew :app:assembleFullDebug :app:assemblePlayDebug :voice-plugin:assembleDebug
./gradlew :app:testPlayDebugUnitTest --tests '*SignalIdDecoderActivationTest' --tests '*DeclaredRateMatrixTest' --tests '*RecordingDecodersTest'
```

To inspect native distributions separately, pass the six CMake binary directories to `check_native_variants.py --full ARM64 X86_64 --play ARM64 X86_64 --voice ARM64 X86_64`. For debug distribution validation add `:app:bundlePlayDebug` to the Gradle build and supplied `--build-type debug` to the distribution checker. Release artifacts can use `tools/voice/check_distribution.py FULL.apk PLAY.apk VOICE.apk PLAY.aab`.

## Acceptance criteria

Check valid header PFCS, late entry and ordered slow data. Verify exact recovered
speech bits/PCM against the pinned independent reference, zero output for rejected
headers, source/gap/epoch/EOF behavior and identical metadata when the voice
provider is unavailable. Both ABIs must build with the intended native link graph.
Use ASan/UBSan where supported. The host replay covers the production SigMF,
pool, JNI, reader/runtime and an in-memory audio sink; Android USB, Binder and
speaker continuity require field qualification.

## Phone acceptance

- [ ] On the target Pixel, enable D-STAR on a known Icom or MMDVM simplex/hotspot or repeater transmission. Send a known 20-character message and a known GPS-A or GGA/RMC fix. Check MY/suffix, YOUR, RPT1/RPT2 and module letters, one active call, one message and a single deduplicated map track. Check portrait, landscape, gear settings and the header enable switch.
- [ ] Record the same transmission as SigMF. Check clean speech in Full, one EOT/history entry and continuous audio across a repeated header. Start mid-call and verify speech begins only after a valid repeated header. Check the stored sample position, recorded UTC and GNSS time separately.
- [ ] Disconnect USB and replay in Full, Play plus the trusted API 2 plugin, Play plus the trusted API 1 plugin, and Play alone. Confirm audible speech for the first two and identical call/text/map metadata for all. Verify the API 1 update notice, unplug/reconnect, app backgrounding, stop, seek and a quick D-STAR → DMR/YSF/M17 switch without stale audio.
- [ ] Use Signal ID on an in-span live signal, on a target requiring a center change, and on the same recording with a fixed center. Check sync-only until a header verifies, correct decoder activation at the measured RF, and refusal of a stale source or impossible fixed-center retune.
- [ ] Run the normal five-minute live RTL diagnostics and check pool gaps, dropped output, speech erasures and audio continuity after startup. Repeat a known transmission on RSP with the same receiver settings where supported. Preserve a short IQ sample and diagnostic log if reception differs.

## Coverage limits

This implementation receives conventional over-the-air D-STAR DV. DD, network/reflector inputs, transmission, high-speed data and proprietary fast-data payloads are outside its scope. Text integrity is limited to ordered complete fragments. GPS-A supports the existing APRS parser’s full-precision uncompressed position formats. Compressed, Mic-E, ambiguous APRS coordinates, other NMEA sentences and vendor-specific position encodings have no map decoder here. A mid-call recording with no intact repeated header cannot identify a caller or produce attributed speech. Phase, drift, sensitivity and audio continuity on an actual RTL/RSP and Pixel remain field acceptance items.
