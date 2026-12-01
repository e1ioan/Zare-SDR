# YSF receive and host verification

The receiver starts in the Digital voice menu or through Library → Decode with on IQ. It uses the same service-owned pool route for live samples and replay. One 12.5 kHz channel carries DN (V/D1 or V/D2), VW (Voice FR), or DW (Data FR). The standard defines the frame layout, dibits, pulse shaping, channel coding and callsign fields. The FT2 manual defines the two-digit DG-ID range. [Yaesu air-interface specification v1.02, sections 3–4 and appendices](https://www.yaesu.com/Files/4CB893D7-1018-01AF-FA97E9E9AD48B50C/Yaesu_Amateur%20Radio%20Digital%20Specs_1V02_EN-GB.pdf) · [FT2 operating manual](https://yaesu.com/Files/DFDF4D53-1B78-7375-E6C7A6E4B192BE13/FT2DR_DE_EH060M203_1608Y-EM-1.pdf)

## Independent references

Use external, pinned source checkouts. Set the environment variables below to their root directories. Use a scratch directory outside the project for generated frames, IQ, reference builds and PCM. The host needs Bash, Python 3.10+, NumPy, SciPy, CMake, a C/C++17 compiler, nlohmann/json headers, and the project's Android/JDK build environment for JNI.

| Variable | Source and revision | What it checks |
|---|---|---|
| `MMDVM` | [MMDVMHost](https://github.com/g4klx/MMDVMHost/tree/94d81993023fe26a56fd4960fd0f94f4c024b31b) | FICH, header and data encoding, error protection of V/D1 and VW speech. The V/D2 test adapter uses the standard's placement, short DCH, the upstream CRC and convolutional encoder. |
| `DSDCC` | [DSDcc](https://github.com/f4exb/dsdcc/tree/f27b32d2df131ae3a376fe72d3fb880ae1f9ede1) | Independent V/D1 and V/D2 speech bits and a separately sliced radio recording. |
| `MBE` | [mbelib](https://github.com/szechyjs/mbelib/tree/9a04ed5c78176a9965f3d43f7aa1b1f5330e771f) | Independent synthesis from recovered bits. The host reference replaces only its excitation RNG to permit numerical comparisons. |
| `OP25` | [boatbod/op25](https://github.com/boatbod/op25/tree/38a37491df4532d932f9f1d5634617af410cb3c9) | Independent 88-bit full-rate decoding. Its decoder uses the published MMDVM air interleave from the test checkout. |
| `YSFCLIENTS` | [YSFClients](https://github.com/g4klx/YSFClients/tree/36106e305060e0dbe961b292c70e49e15fd37415) | YSFGateway's independently decoded DCH, short GPS coordinate and checksum. The host substitutes a local sink for its APRS writer. |

## Generate and test

Run in the project root. Set `OUT` to a writable absolute path and `JSON_INCLUDE` to a directory containing `nlohmann/json.hpp`. Compilation of the replay and Signal ID harnesses uses the project Gradle dependency cache. Use `BUILDING.md` to prepare either a local Android build or the hosted build environment.

```bash
mkdir -p "$OUT"
python3 tools/ysf/fixtures.py "$MMDVM" "$OUT/frames" --include "$JSON_INCLUDE"
bash tools/ysf/build_host.sh "$OUT/host"
python3 tools/ysf/matrix.py "$OUT/frames" "$OUT/host/ysf-host"
python3 tools/ysf/reference.py "$DSDCC" "$MBE" "$OUT/ref"
python3 tools/ysf/check_speech.py "$OUT/frames" "$OUT/host/ysf-host" "$OUT/ref" "$MMDVM" "$MBE" "$OP25"
gateway="$YSFCLIENTS/YSFGateway"
c++ -std=c++17 -O2 -ffunction-sections -fdata-sections -Wl,--gc-sections \
    -I"$gateway" -I"$JSON_INCLUDE" tools/ysf/gps_oracle.cpp \
    "$gateway"/{GPS,YSFFICH,YSFPayload,YSFConvolution,CRC,Golay24128,Timer,Utils}.cpp -o "$OUT/gps-ref"
"$OUT/gps-ref" < "$OUT/frames/frames.bin"
python3 tools/ysf/modulator.py "$OUT/frames" "$OUT/ref/reference" "$OUT/gps-ref"
python3 tools/ysf/field.py "$DSDCC/samples/ysf_f5zoo.dis" "$OUT/ref/reference" "$OUT/gps-ref" "$OUT/host/ysf-host"
./gradlew :core:jar :core:test :app:testFullDebugUnitTest :app:testPlayDebugUnitTest :app:assembleFullRelease :app:bundlePlayRelease
python3 tools/ysf/replay.py "$OUT/frames" "$OUT/host/ysf-host" "$OUT/replay"
"$OUT/host/ysf-lifecycle" < "$OUT/replay/dn.iq"
```

For Signal ID, use the air catalog from `tools/signal_id/catalog_fixtures.py --parts air`, the analog/noise manifest from `tools/signal_id/fixtures.py`, and the M17/DMR manifest from `tools/signal_id/goldens.py`. The optional `--known` recordings add field controls when locally available. Each input manifest must reference accessible local files. Substitute their paths for `AIR`, `FIELD` and `GOLD`.

```bash
python3 tools/signal_id/host.py "$OUT/signal"
python3 tools/ysf/signal_controls.py "$AIR" "$FIELD" "$GOLD" "$OUT/frames" \
    "$OUT/host/ysf-host" "$OUT/signal" "$OUT/controls"
```

For shared-code regressions, `tools/m17/run.sh` runs the independent M17 matrix and JNI replay. Build `dmr_engine_test` from `tools/dmr/CMakeLists.txt` and run it with the pinned DSDcc `samples/dmr_it_8.dis` path. The two reference recordings remain local to the tester.

## Fixtures and acceptance

| Input | SHA-256 |
|---|---|
| 24 generated air frames (`frames.bin`, 2,880 bytes) | `b7572867e07deac6d497a2e176ca1189b137da72d7c6b85dc7a0c0a5746f25d5` |
| Input fields, data and synthetic speech seeds (`requests.bin`, 3,216 bytes) | `20b623fcb48a0eeb3dd1a5712c6042bbe166b02bbe004943c0df5182df9895a3` |
| DSDcc F5ZOO 48 kHz S16LE discriminator capture | `a9d12d1ff8c1b35cac32ba9e6f66c3a8d23cfee275fb6d4b60879d5333134ccd` |
| DSDcc DMR discriminator capture | `92c82c2fd682ece25bbba536cd1f02f703058c6b73ccd8c36cab48a2f89af3c9` |

- `fixtures.py` supplies expected four-octet FICH fields and original DCH bytes before encoding. `matrix.py` uses an independent frequency-domain RRC transmit pulse and an FM integrator. The receiver uses a time-domain matched filter. A separate FM discriminator, the DSDcc symbol slicer and YSFGateway independently recovered all 24 distinct input rows from complex IQ at both +900 and −450 Hz per level. The correct absolute timestamp differs by less than one symbol from the known location of the first transmitted sync. The matrix exercises every declared rate with CU8, CS16_LE and CF32_LE, arbitrary block boundaries, both polarities, wide/narrow deviation, positive/negative offsets and symbol phases.
- Each of two seeded impaired runs recovers the 24 FICH and DCH records. Normal deviation uses 900 Hz per level, +70 ppm clock error, Gaussian sigma 0.07 per IQ component and +90 Hz/s drift. The inverted narrow run uses −450 Hz per level, −55 ppm, sigma 0.06 and −80 Hz/s. Heavy FICH damage rejects the frame. Damage to one header DCH preserves the other CRC-valid channel.
- V/D1 and V/D2 match all 49 bits in 20 and 40 speech units respectively. The deterministic upstream comparison produced RMS differences of 1.488 and 180.530 on the signed 16-bit scale. The fixture limit is 256. The baseline DMR vendor patch corrects the upstream PRBA low-bit allocation. For VW, OP25 and upstream mbelib match all 88 speech bits and all 1,920 samples across 12 units, including the two-unit subheader. The pinned DSDcc VW path disagreed on the same air bytes, so the test prints its result separately. The independent F5ZOO field comparison matches the FICH on 325 aligned frames and 324 mutually CRC-valid DCH blocks byte for byte. All 1,610 V/D2 speech units also match DSDcc on the same hard decisions.
- The short GPS vector represents 41.158333° N, 8.604167° W. The two independently decoded reports reduce to one track point. Failed checksum, invalid coordinate digits, missing DCH, sequence errors and unknown origin withhold publication. The qualified application type is `22 62`. Long GPS (`47 64`) and additional GM layouts await a reference with validated payload length, fix semantics and a known transmitted location. Data bytes remain available for inspection. Altitude, speed, course and GNSS time are unknown.
- The replay harness writes a standard SigMF archive with an original nonzero sample index and recorded UTC. It checks data, dates, start/end samples, PCM values/counts, one-time EOF drain, stale callbacks after replacement, and rapid disable/re-enable. Live display time anchors the source sample clock to local reception time. The native lifecycle test injects a mid-frame gap and an output overflow and verifies recovery.

## Portable speech contract

Both receiver flavors link the YSF recovery path and shared half-rate helper.
Full links the local synthesis codec. Play uses the provider interface and
publishes metadata without PCM if unavailable. The Voice plugin links synthesis
only. Verify link graphs and ABI/token contracts with the shared voice tests.

The caller supplies the admitted FICH fields and 90 payload bytes. recoverSpeech writes up to
five units and returns the valid count. Preserve the first three 20 ms timing slots for data
in a VW subheader and associate its returned units with slots 3 and 4. Header, terminator and
DW frames yield zero. Only serialize the seven or eleven meaningful bytes. Use a new opaque
token for each new call or input epoch. Start the codec with that token and first ordinal,
submit contiguous units in order, and match each response against the live token before playing.
On cancellation, gap or retune retire the session. Drain natural EOF once. Codec::decode returns
false for inactive, duplicate, out-of-order, foreign-token or unsupported-profile submissions.
End is token-scoped. Reset invalidates the active session. The local compatibility bridge owns
one codec instance per existing YsfReader handle. Preserve ReceiverAudioWorker and Wp1AudioReader provider selection.

| Profile | Admission and synthesis |
|---|---|
| V/D1, 2 | Use both counts from the shared nine-byte helper. Erase above three total corrections. |
| V/D2, 2 | First count zero. Count non-unanimous triples. Erase above seven or when the dewhitened pad bit is set. |
| VW, 3 | First count is the corrected systematic-bit distance in Golay word zero. Total includes all four Golay systematic distances and one per nonzero Hamming syndrome. Erase above five. |

Explicit erasures have zeroed bits, return 160 zero samples and leave predictors and RNG alone.
Each admitted unit starts mbelib's two error arguments at zero, regardless of radio correction
counts. The codec uses quality 3, per-session RNG seed 1 and signed-short synthesis.
R/M synthesis status preserves synthesized PCM and advances state, with a concealed outcome.
The legacy aggregate counts both admission erasures and R/M. T without R/M is a tone.

VW recovery uses the inverse of Zare's existing six-column air permutation and the existing
FICH Golay polynomial decoder. The new systematic-word reader applies the 16-bit air whitening
recurrence to the three remaining Golay and three Hamming words. Hamming check columns are
generated from their binary index. Apply a nonzero syndrome at its one-based bit position. Emit systematic
widths 12/12/12/12/11/11/11/7 MSB first. No external oracle sources or ECC tables enter recovery.

### Verification

Use the independent reference and fixture commands above, the shared native codec
contract test and distribution checks in BUILDING.md. Match admitted bit units
and expected PCM, gap/reset behavior and release guards. Check live and USB-free
replay DN/VW/DW with a known transmitter on the phone; known short GPS is supported.
Long GPS and other GM layouts require qualified fixtures.
