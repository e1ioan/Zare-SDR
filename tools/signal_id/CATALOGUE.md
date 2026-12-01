# Signal ID air-interface coverage

One Identify request owns one temporary pool reader. The input is normalized once by the production pool. Absolute sample positions, source generation and contiguous IQ intervals are preserved. Detectors are private to this request. The displayed strength orders integrity-checked units first, verified synchronization second, measured features third and frequency hints last.

## Exact synchronization

The table gives transmitted order. Dibits are MSB first with 00, 01, 10, 11 mapped to +1, +3, −1, −3. The detector checks either discriminator polarity, fits the sync levels, then checks every sync symbol and the supporting bits. Four clock phases search each of 1,600, 2,400 and 4,800 symbols/s. A second phase seeing the same word cannot supply the second occurrence. Each phase tracks its own cadence and polarity. Exact supporting-field checks intentionally leave weak or damaged frames at Features. A pool gap clears all history.

| Result | Rate and wire synchronization | Additional evidence | Minimum box |
|---|---|---|---|
| P25 Phase 1 | C4FM, 4,800 symbols/s. 48-bit FS `5575F5FF77FF`. LDU spacing 864 symbols or 180 ms. | Full 64-bit NID after skipping the interleaved status dibit. DUID must be LDU1 or LDU2, BCH(63,16) remainder and voice parity must pass. HDU-only, TSBK-only, simulcast CQPSK and Phase 2 have no coverage claim. | 10 kHz |
| NXDN 6.25 kHz | 2,400 symbols/s, 20-bit FSW `CDF59`, 192 symbols or 80 ms. | Restore whitening in the LICH. All eight fixed low bits and the parity derived from the high nibble must agree. | 6.25 kHz |
| NXDN 12.5 kHz | 4,800 symbols/s, same FSW and 192 symbols or 40 ms. | Same LICH checks, on this independent symbol clock. The label identifies the air rate and spacing. | 12.5 kHz |
| dPMR | 2,400 symbols/s, FS2 `5FF77D` at 384-symbol intervals or 160 ms. | Descramble and deinterleave all 72 CCH bits. Six Hamming(12,8) syndromes, CRC-7 and an even FS2 frame number must pass. Covers recurring communications frames. | 6.25 kHz |
| D-STAR DV | 4,800 binary symbols/s. On-air bytes `55 2D 16` are LSB first, serial bits `AAB468`. Slow-data superframe repeats every 2,016 bits or 420 ms. | Check the descrambled slow-data type/filler in the following DV frame. Coverage is the DV GMSK path including late entry. | 8 kHz |
| Yaesu System Fusion | 4,800 symbols/s, 40-bit FSW `D471C9634D`, 480 symbols or 100 ms. | Deinterleave and validate the following 100 dibits. Check the terminated rate-1/2 convolutional code, all four extended Golay words and FICH CRC-16. This identifies the shared YSF framing. | 12.5 kHz |
| FLEX 1600/2 | Binary, 1,600 bit/s. Sync 1 mode field `78F35939 5555 870CA6C6`. Legal interval 3,000 bits or 1.875 s. | Check the exact 64-bit mode marker and the 16-bit inverse-A tail or bit-dotting sequence accepted by the pinned encoders, followed by a BCH(31,21) FIW with even parity and nibble checksum. Covers 1,600 bit/s two-level FLEX. Existing POCSAG uses its own 544-bit batch and BCH checks at 512, 1,200 and 2,400 bit/s. | 12.5 kHz |

A cadence tolerance of one symbol accommodates sampling-grid rounding. A single occurrence, including across a discontinuity, cannot earn Sync found. At least two complete qualifying structures must fit the observation.

**Protocol references and independent fixture sources**

- P25 uses ANSI/TIA-102.BAAA-A (September 2003), §§8–9. NXDN uses the NXDN Technical Standard, Part 1-A Common Air Interface, v2.0 (July 2016). The independent P25 NID, NXDN LICH and whitening fixtures come from MMDVMHost. [P25](https://qsl.net/kb9mwr/projects/dv/apco25/TIA-102-BAAA-A-Project_25-FDMA-Common_Air_Interface.pdf) · [NXDN Forum standards index](https://www.nxdn-forum.com/resources/data/NXDN%20Industry%20Update%20IWCE%202017.pdf) · [MMDVMHost revision](https://github.com/g4klx/MMDVMHost/tree/94d81993023fe26a56fd4960fd0f94f4c024b31b)
- dPMR uses ETSI TS 102 658 v2.6.1 (January 2019). The test producer reads FS2 and uses the independent DSDcc Hamming encoder. [ETSI](https://www.etsi.org/deliver/etsi_ts/102600_102699/102658/02.06.01_60/ts_102658v020601p.pdf) · [DSDcc revision](https://github.com/f4exb/dsdcc/tree/f27b32d2df131ae3a376fe72d3fb880ae1f9ede1)
- D-STAR uses JARL's Digitalization Technology Standard for Amateur Radio v6.0. YSF uses Yaesu's Amateur Radio Digital Standards v1.02. The test driver links MMDVMHost's D-STAR idle/sync frames and its YSF FICH transmitter from the revision above. [JARL](https://www.jarl.org/English/7_dstar/STD6_0_E.pdf) · [Yaesu](https://public2024.yaesu.com/Files/DFDF4D53-1B78-7375-E6C7A6E4B192BE13/Yaesu_Amateur%20Radio%20Digital%20Specs_1V02_EN-GB.pdf)
- FLEX uses Motorola MC68181/D, Rev. 0, Appendix A. The test generator extracts the transmitted mode vectors from gr-mixalot and reproduces its systematic IT++ encoder convention and FIW checksum for four frame numbers. The unused bits of the header-only controls are randomized. Separately, multimon-ng encodes an entire “ZARE FLEX” message, FLEX_NEXT decodes it independently, and the full encoded data blocks are carried into IQ at network cadence. Its post-marker bit dotting and gr-mixalot’s inverse-A tail are both covered. [multimon-ng revision](https://github.com/EliasOenal/multimon-ng/tree/10c0aeb68bc78a58b7019a45ab4e1bfee4fc9592) [Motorola](https://assets.sourcengine.com/datasheets/fe34aa9a-0e8c-444c-ba68-ad6c4142eed4.pdf) · [gr-mixalot revision](https://github.com/unsynchronized/gr-mixalot/tree/beae13525fecd4e62819a6b6b4544a9185835182)

## Existing validators

| Family | What earns the result | Positive RF and limits |
|---|---|---|
| Wenet Classic / v2 | Confirmed after the corresponding private modem returns a full 256-byte transport payload with valid CRC-16 after LDPC decoding. A payload earns the additional SSDV label only through the existing SSDV packet validator. | Upstream Classic/v2 FSK IQ, offset/noise, midstream entry, incomplete and damaged units. 420/350 kHz minimum respectively. An independently encoded image passes. A valid transport with a plausible image prefix retains the ordinary Wenet result. |
| Horus Binary v1 / v2 | Confirmed for actual 22/32-byte Golay-decoded data with passing payload CRC-16. | Upstream 100-baud 4FSK IQ for both lengths, including an independently encoded bad CRC. Minimum selection 16 kHz. |
| Analog SSTV | Both 1900 Hz leaders and their short break, an even-parity VIS header, then at least three observed horizontal sync pulses at that specific mode's period earn Sync found. The feed is private FM audio upstream of volume, squelch and speaker output. | Robot 36/72 Color, Martin 1/2, Scottie 1/2/DX, PD 50/90/120/180, Wraase SC2-180. Tested each from the start, mid-picture, with RF offset/noise, wrong timing, wrong parity and header alone. A mid-picture period alone leaves the mode unknown. Minimum selection 10 kHz. |
| Wide ISM FSK | Private, translated IQ feeds the existing 165 kHz low-pass and weather parser. WH51 requires CRC-8, sum and field structure. Bresser 6-in-1 requires a 16-bit LFSR digest and byte sum. Bresser 5-in-1 requires the complementary half, population checksum and field structure. | Independent recorded IQ for WH51, Bresser 5-in-1 and Bresser 6-in-1. Wireless M-Bus is a near-miss control. A valid, stronger sensor moved 302 kHz outside the target fails. Full minimum selection 330 kHz. |

Packet spacing is unconstrained for Balloon and weather data. A complete valid packet after an arbitrary pause remains valid. Partial units, failed integrity and other air protocols exercise their negative path. Identify never sends these results to an image gallery, map, upload service, audio sink or decoder packet history.

Wenet and Horus source archives, transmitter and demodulator checks are pinned in `tools/balloon` and `native/{wenet,horus,ssdv}`. The SSTV fixture generator uses pySSTV revision c264d6a3c198af852d87df8af737ffb1443f610e and the existing Robot72/PD50 reference WAVs from the project. ISM IQ and the independent rtl_433 oracle have exact commit and SHA-256 entries in `tools/ism/fsk-expansion-fixtures.json`. [Wenet](https://github.com/projecthorus/wenet/tree/bb97d2c0adc8ad3af5dc53babb4b9408ac3c1ce3) · [Horus](https://github.com/projecthorus/horusdemodlib/tree/679f6057576e5d18baaea46aa22854d47c7002dc) · [SSTV timing](https://www.classicsstv.com/downloads/daytonpaper.pdf) · [pySSTV](https://github.com/dnet/pySSTV/tree/c264d6a3c198af852d87df8af737ffb1443f610e) · [rtl_433 tests](https://github.com/merbanan/rtl_433_tests/tree/1bd5af52f389f0150bda566437e7d5e17e11fc7f)

## Target selection and isolation

The selection uses the existing 2,048-bin spectrum. A bin covers source rate / 2,048 Hz regardless of pinch zoom. Magnifying a display never creates extra frequency resolution. Target opens at a minimum 4× display zoom. One-finger drag uses the receiver's 0.05 Fine multiplier. Tapping either plot places the marker. Nudging uses the exact selected channel step. Cancel, Back and Identify discard the temporary viewport.

Peaks require 6 dB of local prominence on both sides within 20 bins, and at least 6 dB above half the local bins. A raw-only burst needs 10 dB above half the local bins. Snap chooses the nearest visible apex within five source FFT bins, then higher level, then lower frequency. The short hold expires after 1.4 s. A stored burst supplies its own coherent edges. Chips refresh at one-second intervals and keep their order across near ties within 2 dB, matching frequency within two bins. Selecting a chip keeps its frequency even if the ranking later changes.

Both −10 dB crossings are interpolated on the same spectrum, stopping at a valley before a distinct neighbor. A plateau uses its middle bin. Two lobes separated by 2–10 bins may be grouped when their tops differ by at most 3 dB and the valley stays within 7 dB of the lower top. The midpoint of the outer crossings becomes the emission center. A missing crossing, a sub-bin width or an unresolved edge yields the labelled fallback. A weak or hopping signal can be placed manually with Snap off.

Full width ranges from 2,500 Hz to 2 MHz, bounded by the usable input and the distance to its edges. Defaults are 25 kHz on the AIS lanes, 200 kHz in broadcast FM, up to 2 MHz around 1090 MHz and 15 kHz elsewhere. Width, source span, target frequency and display zoom are distinct. A box above 40 kHz measures original-rate, in-box Hann-bin energy and 99% occupied bandwidth. A narrower box uses the translated complex channel and its time/frequency measurements. Real filters have finite transitions. The selected −10 dB width and the observation's 99% occupied bandwidth measure different quantities.

Narrow-channel guard noise is estimated from the difference between the aligned broad and narrow IQ, using the equivalent noise bandwidth ratio of the actual shared converter plans. The calibration integrates the FIR responses and the normalized two-boxcar decimation noise spectrum. It is an estimate for white source noise, not a measurement of actual receiver noise coloration or adjacent-channel interference. When the residual equivalent one-sided bandwidth falls below 3 kHz, use the quiet power percentile unless the measured guard is clearly quieter (a strong centered carrier can fill the entire observation). With neither reliable guard nor quieter intervals, in-band noise and continuous wide modulation cannot always be separated. The narrower filters have fewer independent noise samples in each millisecond, hence the onset gate requires 2–6 consecutive qualifying bins depending on calibrated bandwidth, retaining the first qualifying bin as the start. This can reject very short bursts at tiny widths; the envelope still shows their measured samples. Do not treat feature estimates as protocol proof. The wide FFT box keeps its independent existing guard estimator. Verify the formula across the declared rates, widths and filter-length boundary with:

```sh
g++ -std=c++17 -O3 -ffp-contract=off tools/signal_id/NoiseCalibration.cpp -o /tmp/zare-sigid-noise
/tmp/zare-sigid-noise
```

Run the end-to-end pure-noise/keyed-tone width sweep after building `:core:jar` and the production host reader with `tools/signal_id/host.py`:

```sh
python3 tools/signal_id/noise_width_fixtures.py /tmp/zare-sigid-widths
python3 tools/signal_id/host.py /tmp/zare-sigid-host /tmp/zare-sigid-widths/manifest.json /tmp/zare-sigid-widths/results.jsonl
python3 tools/signal_id/noise_width_fixtures.py --verify /tmp/zare-sigid-widths/results.jsonl
```

The target UI opens no reader. Only Identify attaches the temporary reader. The owner resets on discontinuity, cancels obsolete requests, and rechecks session, generation, command revision, rate, span, target, tuning lock and decoder eligibility before an explicit activation. A sealed short EOF card stays readable. Opening a supported sync-only result uses the same guarded action as Confirmed. An unsupported air interface remains identifiable.
