# Zare: device-independent IQ pipeline

Current architecture and contracts. Public release notes belong in [CHANGELOG.md](CHANGELOG.md).

## 1. Architecture

Every supported live and IQ replay source publishes native-format blocks through one
acquisition boundary and one native IQ pool. The pool converts CU8, CS16_LE or CF32_LE
once into normalized Float complex samples. Independent bounded consumers provide spectrum,
VFO audio/MPX, ACARS, AIS, RS41, ISM, ADS-B, digital voice, Balloon and Signal ID.
APRS/SSTV consume fixed-clock PCM;
RDS consumes WFM MPX. RadioService owns USB, playback, focus and notification lifetime.
There is no legacy/pool switch or dedicated RSP FM route.

Encoding selects conversion only. Each protocol uses its shared DSP after conversion.
Raw plugin compatibility adapters call the same normalization and DSP; they are not
runtime fallbacks. DMR has one non-templated Float frontend; its S16
discriminator/codec boundary is intentional. CF32 replay does not imply CF32 USB support.

## 3. Source and pool contracts

- SdrSource supplies explicit rate capabilities, actual format, frequency/rate combinations,
  block limits, gain/control constraints and usable hardware bandwidth. Stored requests
  are device independent; validate capabilities when applying a request, not when reading
  a backup for a receiver that may be disconnected.
- Borrowed blocks carry byte count and original complex-sample position. Never confuse
  bytes, scalar components and complex samples. The callback owns its storage; retained
  data must be copied into bounded owned memory before returning.
- CU8 levels are `(code - 127.5f) / 127.5f`; signed CS16 little-endian levels are
  `code / 32768.0f`. Canonical native definitions live in native/common/iq_normalization.h.
  Preserve all CS16 bits. Device bit-depth/rail metadata must never be guessed from names.
- The acquisition producer never waits for a consumer, playback, disk, JNI delivery or UI.
  Slots, output rings and worker scratch are bounded. No allocation or retained slot
  pointers on leases. Consumer construction/control work may allocate before publication.
- Consumers own independent cursors/workers. A slow or failed consumer cannot stall RF
  acquisition or a peer. Queue depth is sized by actual sample rate and block duration;
  the normal pool depth is 150 ms, not a fixed count borrowed from another source rate.
- Known gaps carry original missing-sample extents. Unknown loss stays unknown. Never
  insert invented IQ, advance a clock from wall time, or count downstream loss as USB loss.
- Source, generation, epoch, configuration revision and key/audio generations are distinct
  gates. Check currency again at final publication to history, maps, speech and recording.
  Retune/disable/stop must reject copied and in-flight stale results.
- Retire invalidates publication before detach. Do not release workers, native handles or
  Android USB descriptors while callbacks/leases still use them. Stop completion is owner
  cleanup completion, not merely a UI running flag.
- Blocking readiness wakes replace idle polling. Progress includes valid zero-output
  startup blocks. Natural EOF drains accepted input to its fence and publishes completion
  once. Stop, seek, retune and cancellation are not natural EOF.

The implementation and its memory-order comments in app/src/main/cpp/pool are authoritative.
Architecture sketches are not a substitute for the atomic-order proof or sanitizer tests.
Kotlin PoolRoute owns attach/read/currency/retune/gaps/progress/EOF/retire/detach lifecycle;
decoder adapters supply protocol reading and delivery, not a second lifecycle.

## 4. Consumers and rate adaptation

Rate support is the intersection of backend acquisition capabilities and consumer
format/rate/bandwidth requirements. Frequency translation, filtering, delay and output
sample clocks belong to the consumer branch. A rate match alone is insufficient when
hardware filtering excludes part of a requested channel bank.

Spectrum and ADS-B retain high-rate input. Multichannel ACARS retains the captured span
until channels are selected. WFM produces fixed-clock PCM and MPX; other VFO modes
produce fixed-clock PCM before playback gain, squelch and adaptive output resampling.
Protocol clocks never come from Android playback.

The shared implementation in native/common/complex_rate_converter.h serves eligible
AM/NFM/SSB, WFM/RDS, AIS, RS41, ISM, DMR and ACARS branches after their existing channel selection or
translation. It preserves each branch's filtering, arithmetic and source clocks; it is
not a universal pool-wide 256 kS/s bottleneck. Existing rate eligibility, bounded storage,
filter delay, source-index mapping and gap/EOF semantics remain explicit. ACARS retains
its bank span until per-channel translation; WFM retains its wide RF filter and fixed
256 kHz MPX / 64 kHz mono PCM outputs.

## 8. Device controls and eligibility

Capabilities.sampleRatesAt(frequency) and capabilities.controls(config) drive UI and
application validation. Backends declare their own rates; the generic model has no RTL
rate default. RTL acquires CU8 and its rate/tuner table is in RtlCapabilities. RSP1A/B
acquire CS16_LE with native rate, usable bandwidth and delivered resolution declared
by the backend's acquisition catalog.
RSP LNA and IF reduction are writable; band transitions clamp LNA and show the applied
change. Bias-T remains off/rejected until hardware GPIO/voltage evidence supports it.
Do not infer authenticity, arbitrary hardware support or qualification from USB IDs.

## 9. Recording and replay

The raw tap precedes pool conversion and uses independent bounded disk work. Preserve
native encoding, center, actual rate, original sample origin and discontinuities.
SigMF archives carry the actual encoding and metadata. ASDRIQ01/02 remain CU8 compatibility formats;
accept their recorded rates without treating a file as a connected RTL receiver.
No silent reinterpretation or re-quantization. Playback uses the same pool consumers.
WAV is a separate PCM source, never synthetic RF. Its original file clock is preserved.
DMR automatic capture has one call-journal consumer, native-format pre-roll/tail, bounded
quotas and manual-capture priority. No key material is written to IQ or metadata.

## 10. Validation and acceptance

Use deterministic payload/field/integrity and original-clock expectations, irregular
blocks, gaps, overflow, retune, key/source changes, stop and natural EOF. Neutral input
refactors retain valid outputs. Additional integrity-validated weak-signal recovery is
allowed; it must not weaken malformed/noise/privacy rejection. Precision differences
between ADC formats can change recoverable RF packets.

Run focused checks for the changed behavior and applicable build checks. Broad suites
requiring unavailable optional ISM recordings must state that limitation explicitly;
never commit global test exclusions. Host/generated results are not phone RF acceptance.
For live checks, normally use five minutes and extend only for a demonstrated problem.
Do not reopen legacy/pool comparisons. FM loss acceptance is no drops after roughly the
first ten startup seconds, with every drop correctly flagged; startup is reported separately.

## 15. Anti-spaghetti rules

1. **No device names below the backend layer.** `RSP`, `RTL`, `Airspy` must not appear in the pool, consumers, decoders, spectrum, recording logic or UI rendering logic. Use `Capabilities` and `DeviceControl`.
2. **One conversion point.** The pool converter and shared normalization helpers turn wire bytes into Float IQ. Raw plugin adapters use those same helpers before shared DSP; no runtime legacy-format fallback.
3. **One live path per consumer.** Use the shared pool and retain one active implementation.
4. **Producer never waits, consumers never block each other.** Every consumer has its own worker, cursor and drop counter.
5. **No hot-path allocation, no stored pointers into pool slots.**
6. **Units in names.** `count` = complex samples; `byteCount` = bytes. Never `count / 2`. Levels in dBFS / full-scale units, never in CU8 units outside the compatibility path.
7. **Behavior-neutral refactors keep exact decoded-output goldens.** Intended behavior changes go in separate commits with new goldens and a stated reason.
8. **Hardware limits are qualified data.** Widening an RSP (or any device) range, rate or gain limit requires a recorded hardware test.
9. **No new code in `MainActivity.kt` or `RadioController.kt`.** New work goes in its own files; files over ~800 lines are split before being extended.
10. **Device controls are data.** The UI renders `capabilities.controls`; adding a control never edits Compose code.

---

## 16. Adding a device

1. Add a backend SdrSource and DeviceRegistry USB entry with read-only capabilities and
   its source factory. Keep hardware names/protocols below the source boundary.
2. Declare actual frequency/rate/filter combinations, encoding, block limits, controls,
   cancellation and loss-counter semantics. Obtain permission and own the FD through
   cleanup. Stream typed native bytes and monotonic original complex indices.
3. Add a shared converter only for a genuinely new wire encoding. Never add a receiver-
   specific decoder, receiver-name branch, reduced-precision adapter or playback clock.
4. Existing consumers negotiate their declared rates/bandwidths. A new device is not a
   promise that every consumer supports every advertised rate; implement/qualify missing
   consumer rate adaptation independently.
5. Test validation before open, borrowed ownership, known/unlocated gaps, cancellation,
   stale publication and independent peers. Verify native ABI/signing/package contents.
   Keep exact driver source, patches, licenses and provenance in the published source.
6. Qualify hardware on the phone separately from host fixtures and record remaining
   limitations in the release notes. Do not advertise additional boards or unsafe GPIO controls.

