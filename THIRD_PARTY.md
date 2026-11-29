# Third-party components

- Gradle 8.11.1 wrapper scripts/JAR: Gradle Inc., Apache-2.0. https://github.com/gradle/gradle/tree/v8.11.1
- Kotlin and Compose compiler 2.1.20: JetBrains, Apache-2.0. https://github.com/JetBrains/kotlin
- AndroidX / Jetpack Compose: Android Open Source Project, Apache-2.0. https://android.googlesource.com/platform/frameworks/support/
- Android Gradle Plugin: Android Open Source Project, Apache-2.0. https://android.googlesource.com/platform/tools/base/
- JUnit 4 (test dependency): EPL-1.0. https://github.com/junit-team/junit4
- Android NDK C++ runtime: LLVM libc++, Apache-2.0 with LLVM exceptions and upstream notices. https://github.com/llvm/llvm-project/tree/main/libcxx
- SDR Driver (`marto.rtl_tcp_andro`): separately installed external application, GPL-2.0-or-later source headers, with component-specific licenses. Not bundled. https://github.com/signalwareltd/rtl_tcp_andro-

The FFT and RTL-TCP client in this repository are original implementations. Driver source was consulted for the documented protocol, not copied into this app. Consult upstream notices before redistributing dependencies or changing the integration strategy.

- Decoder test fixtures use bundled pySSTV encoder source, MIT, commit c264d6a3c198af852d87df8af737ffb1443f610e; license in core/src/test/resources/decoders/pysstv/LICENSE. Test audio/card and local fixture harnesses are CC0-1.0. Independent Robot36 oracle sources are not linked into the app. See docs/features/decoders/FIXTURES.md.

- MapLibre Native Android OpenGL 13.7.1, BSD-2-Clause. License preserved in licenses/MapLibre-LICENSE.md and APK assets/licenses. https://github.com/maplibre/maplibre-native/tree/android-v13.7.1
- OkHttp 4.12.0, Apache-2.0. License preserved in licenses/OkHttp-LICENSE.txt and APK assets/licenses. https://github.com/square/okhttp/tree/parent-4.12.0
- OpenFreeMap Liberty basemap with OpenMapTiles/OpenStreetMap contributor attribution. See licenses/RECEIVED_MAP_NOTICES.md.
- Dire Wolf 1.7 is independent GPL-2.0 test-only tooling; complete upstream archive and notices in tools/aprs/vendor and tools/aprs/NOTICE.md. No Dire Wolf code, native library, archive or fixture audio is linked/packaged in the APK.

- AIS validation uses pinned, test-only AIS-catcher/gr-ais GPL-3.0-or-later and pyais MIT sources. Full archives, notices and hashes are in tools/ais/NOTICE.md and tools/ais/vendor. The bounded runtime MSK recovery adapts AIS-catcher's GPL-3.0-or-later PhaseSearchEMA method; attribution and corresponding-source pin are in licenses/AIS_MSK_RECOVERY.txt. No standalone test executable, gr-ais/pyais code or IQ fixture is packaged in the APK.

ADS-B fixtures use pinned dump1090 as an independent test oracle. Full source/license/provenance are under tools/adsb. The full-resolution ADS-B sampling-phase recovery in app/src/main/cpp/adsb_frontend.cpp adapts its phase enhancement algorithm, credited to Oliver Jowett. This limited runtime adaptation is BSD-3-Clause, with the copyright and conditions preserved in licenses/ADSB_PHASE_LICENSE.txt and app/src/main/assets/licenses/ADSB_PHASE_LICENSE.txt. The standalone dump1090 oracle remains test tooling.

## Headless DMR qualification (0.40.0)

DMR-only DSDcc extraction: f27b32d2df131ae3a376fe72d3fb880ae1f9ede1,
Copyright 2016-2017 Edouard Griffiths F4EXB and retained file notices.
Conservatively GPL-3.0-only for the adopted incomplete upstream headers.
D-Star descramble.cpp/h (GPL-2.0-only) and other protocol engines are excluded.

mbelib: 9a04ed5c78176a9965f3d43f7aa1b1f5330e771f, ISC. Retain
mbelib-COPYRIGHT.txt and mbelib-PATENT-NOTICE.txt. Source permission does not
resolve codec patent rights; this experimental build makes no patent-clearance
claim. No commercial/public codec-distribution clearance is recorded.

Local changes are recorded in tools/dmr/prepare_vendor.py and PINNED.json.
JMBE and MMDVMHost are external test-only references, not APK dependencies.
No off-air recording, proprietary codec binary, decryption or trunk-following
implementation is included. See docs/DMR_BACKEND_DECISION.md.

DMR continuation (0.40.4 source handoff): `tools/dmr/patch_aux_context.py`
adds bounded, typed alias/GPS LC continuation to the local DSDcc extraction,
without interpreting auxiliary payload as service options or caller IDs. Native
DSDcc hashes are updated in PINNED.json; upstream commits/licenses are unchanged.
The extra SlotType/Golay code is used only by the external MMDVM test encoder,
not linked into Android. ETSI specifications are referenced, not redistributed.

DMR repeater timing source continuation (2026-11-06):
`tools/dmr/patch_repeater_timing.py` changes only local DSDcc repeater symbol
acquisition/tracking. Upstream pin/license unchanged; per-file hashes and PCM
qualification are updated in PINNED.json. DSD-FME at the already evaluated pin
was used externally for comparison, with no source changes, redistribution or
runtime dependency; its upstream ISC/GPL notices remain its own.

DMR BPTC recovery (2026-11-06): original GPL-3.0-or-later helper
`native/dmr/dmr_bptc.h`, using the existing DSDcc Hamming encoder to construct
bounded syndrome tables. DSDcc hook is reproduced by patch_bptc_recovery.py;
upstream pins/licenses unchanged. Independent MMDVM encoder/oracle stays external
and test-only. No downloaded decoder, decryption or new runtime dependency.

DMR matched sampling (2026-11-06): `native/dmr/dmr_symbol_sync.h` is original
GPL-3.0-or-later code with analytically generated RRC coefficients. Pinned OP25,
SDRtrunk, SDRangel and DSD-FME were read/tested for comparison; no source from
those additional projects was linked or bundled in this increment. See
`docs/DMR_MATCHED_RESEARCH.md` and `tools/dmr/MATCHED_RESEARCH.json` for inspected
revisions, paths and licenses. Existing DSDcc/mbelib obligations remain unchanged.


## DMR keyed AES increment (0.40.15 source-only handoff)

- `native/vendor/tiny-aes/{aes.c,aes.h,unlicense.txt}`: kokke/tiny-AES-c,
  commit `23856752fbd139da0b8ca6e471a13d5bcc99a08d`, **Unlicense**, unchanged.
  Portable AES-128/AES-256 block encryption (`CBC=0 CTR=0 ECB=1`), compiled
  separately with isolated symbols by original Zare `native/dmr/aes_variant.c`
  (GPL-3.0-or-later); vendor source unchanged.
  Original Zare code implements DMRA OFB framing; ECB is only the underlying
  single-block primitive, not the voice encryption mode. This small table-based
  primitive is not a constant-time key vault. No Android OpenSSL dependency.
- `native/dmr/dmr_privacy.*`: original GPL-3.0-or-later BPTC/CRC and AES profile
  glue. Profile research: DSD-FME commit
  `587181f4dea29f1ce73758f7f0e6f940b5c5a028`, `src/dmr_pi.c`, `src/dsd_mbe.c`,
  `src/dmr_dburst.c`. No FME source is copied or linked into the application.
- DSDcc modifications are reproduced by `patch_keyed_data.py` (raw data bursts
  and absolute AMBE ordinal) and `patch_mobile_data.py` (MS data sync-derived
  level thresholds). Upstream DSDcc GPL-3.0-only notices retained.
- External **test-only** OpenSSL/libcrypto supplies an independent AES OFB
  oracle; MMDVMHost (existing pinned GPL-2.0-or-later checkout) supplies the
  independent data/AMBE/LC encoder. Neither is shipped or linked into Android.
  Test fixtures derived from `dmr_it_8.dis` remain external and are excluded.
  AES test key `00 01 ... 1f` is a public synthetic test vector, not a user key.

Every vendored file hash and exact dependency commit is in
`tools/dmr/PINNED.json`. Existing mbelib ISC/patent notice still applies.


## DMR ARC4 increment (0.40.20 source-only handoff)

Original GPL-3.0-or-later ARC4 primitive/profile code in `native/dmr/dmr_privacy.*`;
no new runtime dependency and no vendor changes. DSD-FME pinned research paths
are recorded in `tools/dmr/PINNED.json`; no FME code imported. Test-only
OpenSSL3 legacy RC4 provider supplies an independent oracle. RFC6229 numerical
vectors in `tools/dmr/arc4_oracle_test.cpp` retain attribution and the notice in
`licenses/RFC6229-TEST-VECTORS.txt`. MMDVM/JMBE pins and prior licenses remain.

## Experimental RSP1A probe (debug APK)

OpenRSP 3.15.2-46: Copyright (C) 2026 the OpenRSP authors,
GPL-3.0-or-later. Complete unmodified release source and file notices are in
`native/vendor/openrsp-3.15.2-46`, including `COPYING` and the bridge firmware
source. The embedded common RAM firmware in `native/rsp/firmware_image.h` was
built from that source with SDCC 4.2.0; no proprietary driver/firmware was copied.
Sources, hashes, compiler pins and audit: `tools/rsp/PINNED.json` and
`docs/rsp/FEASIBILITY.md`. Source: https://openrsp.dev/downloads

The probe reuses the baseline libusb 1.0.27 source (LGPL-2.1-or-later), built as a
separately hidden native dependency. Its source and COPYING remain under
`native/vendor/libusb-1.0.27`. No existing libusb files were changed. Debug APKs carry the OpenRSP license and firmware provenance in assets/licenses.
libmirisdr candidates were research-only and are not bundled or linked.

## Satellite propagation

Orekit 13.1.2 and its Hipparchus 4.0.2 runtime modules are Apache-2.0. Exact artifacts,
POMs, hashes and upstream embedded notices are retained in licenses/RUNTIME_DEPENDENCIES.json,
licenses/MAVEN-EVIDENCE.txt and the matching app license assets. No upstream propagation
source was copied or modified; Gradle resolves the pinned dependency. Independent published
verification data and test-only Python oracle provenance are documented in
tools/satellite/ORACLE_NOTICE.md. Orbital provider data and user radio profiles are separate
from runtime library licensing.

## Optional ADS-B online aircraft information

When explicitly enabled, Zare queries the public adsbdb API for the selected
received aircraft's identity fields. Aircraft database attribution: adsbdb and
PlaneBase. Credited thumbnails use Airport-Data's documented thumbnail API; the
photographer is shown beside the image and both image and credit link to the
original photo page. Lookup results and thumbnails have bounded memory-only
caches; datasets and photographs are not bundled, re-hosted, or added to exports.
No provider SDK or source implementation is linked. Existing app dependencies
perform HTTPS/JSON/image decoding. No route dataset or external aircraft-position
feed is requested. Free API access does not relicense the providers' underlying
data or photographs. See docs/ADS_B_ONLINE.md and PRIVACY.md for behavior and sources.

## Balloon SSDV foundation (1.1.0 work in progress)

SSDV, Philip Heron, GPL-3.0-or-later, pinned Codeberg commit
`d1ceda81b69f88741396f3e052b50c8ae40efb76`. Its Phil Karn RS codec retains its
LGPL headers (no version stated). Selected source, COPYING, local changes and
allocation/thread audit: `native/ssdv/NOTICE.md`. Complete unmodified test-only
source: `tools/balloon/ssdv-upstream-d1ceda81.tar.gz`. Not yet linked into Android.

## Wenet modem and pool foundation (1.1.0 work in progress)

Pinned projecthorus/wenet `bb97d2c0adc8ad3af5dc53babb4b9408ac3c1ce3`:
LGPL-2.1 FSK/framing sources, BSD-3-Clause KISS FFT, repository GPL-v3 LDPC/tables.
Selected files, retained grants, local bounds/safety changes and hashes are in
`native/wenet/NOTICE.md` and `PINNED.json`. Full unmodified test oracle source is
bundled separately in `tools/balloon/wenet-upstream-bb97d2c0.tar.gz`. This native
increment is not yet registered in the Android receiver or linked into its APK.

- Horus v1/v2: libhorus v0.4.0 (679f6057576e5d18baaea46aa22854d47c7002dc), LGPL-2.1; embedded KISS FFT BSD-3-Clause. Full pin, archive, local patch and notices: native/horus/NOTICE.md and PINNED.json. Native C runtime only.

- Astronomy Engine v2.1.19: MIT, Don Cross. Unmodified pinned Kotlin source in core/.../AstronomyEngineReference.kt; license in licenses/Astronomy-Engine-MIT.txt and APK assets. No ephemeris download.
- Pointing star catalogue: 21-row adapted HYG v4.1, David Nash/Astronexus, CC BY-SA 4.0; source/changes in licenses/Pointing-stars-CC-BY-SA-4.0.txt.

## Motorola Basic Privacy voice

The number-to-word table in MotorolaBasicPrivacyKey.kt comes from DSD-FME
`include/bp.h`, copyright (C) 2010 DSD Author, ISC. The corresponding source
notice is in `licenses/DSD-FME-BASIC-PRIVACY-ISC.txt` and the app's license
assets. The receive transform in `native/dmr/dmr_privacy.cpp` is an independent
bitwise implementation of the frame ordering documented by `src/dsd_mbe.c`.
Each 49-bit AMBE word uses a fresh 48-bit mask (MSB first). The first 16-bit
word is masked with 0xFF0F, and the following two words use all 16 bits.
The final AMBE bit passes through. The lookup uses the supplied key number.
An explicitly entered four-digit hex key supplies the 16-bit word directly.

Pinned reference, commit `d6b64f35b09f7886cef7b996ead1f910521cb6ac`.
[Number table](https://github.com/lwvmobile/dsd-fme/blob/d6b64f35b09f7886cef7b996ead1f910521cb6ac/include/bp.h) · [Voice transform](https://github.com/lwvmobile/dsd-fme/blob/d6b64f35b09f7886cef7b996ead1f910521cb6ac/src/dsd_mbe.c) · [License](https://github.com/lwvmobile/dsd-fme/blob/d6b64f35b09f7886cef7b996ead1f910521cb6ac/COPYRIGHT)

Both receiver flavors include DMR protocol decoding and key handling. The Full flavor and optional codec plugin include mbelib synthesis. Play excludes mbelib from its production native graph. See [common half-rate recovery provenance](native/common/AMBE_HALF_RATE.md).

## M17

M17 own-key reception reuses the vendored tiny-AES-c block primitive pinned above. The new stream and JNI code in `native/m17/crypto/` uses LGPL-2.1-or-later and builds into the replaceable Codec 2 shared library. The independent host test compiles an adapter against [DSD-neo at add257aac9f9834cea6e80325df5e6e7dfc7dd8c](https://github.com/arancormonk/dsd-neo/tree/add257aac9f9834cea6e80325df5e6e7dfc7dd8c). DSD-neo is a test dependency only.


Codec 2 1.2.0 is pinned at `06d4c11e699b0351765f10398abb4f663a984f36`. Zare builds 3200 and 1600 speech into a separately replaceable LGPL-2.1 shared library for both ABIs in debug and release. The vendored sources include KISS FFT under BSD-3-Clause. The source inventory, PRNG change and rebuild instructions are in native/vendor/codec2-speech/README.md. Copyright and license texts are retained in the source and included in app assets. [Codec 2 source](https://github.com/drowe67/codec2/tree/06d4c11e699b0351765f10398abb4f663a984f36)

The RF implementation follows the public M17 specification 2.1.1 at `9ae2874d8bd44e2d32fae85f7650a23f6bcee5d3`. Independent tests build libm17 v1.4.3 at `49c3010ab180108286178051be882947ecc14e74` as a host-only transmitter, and separately run the OpenDMR firmware transmitter at `9346b7b807b2c3f8dd7a29ff4cbc2017dd6a7823` on generated audio. The app ships Zare's receive implementation. External transmitter tools remain in separately checked out test workspaces. [M17 specification](https://github.com/M17-Project/M17_spec/tree/9ae2874d8bd44e2d32fae85f7650a23f6bcee5d3) · [libm17](https://github.com/M17-Project/libm17/tree/49c3010ab180108286178051be882947ecc14e74) · [OpenDMR](https://github.com/va3bpf/OpenDMR/tree/9346b7b807b2c3f8dd7a29ff4cbc2017dd6a7823/m17)

## Yaesu System Fusion

YSF speech recovery now uses the common half-rate helper and a separate full-rate channel recovery implementation. Both are compiled into the receiver while the mbelib synthesis adapters are optional.

The YSF decoder reuses Zare’s pinned DSDcc DMR speech interleave and mbelib 2450 code. Two files from the existing mbelib revision extend the same runtime library for the VW 4400-bit/s synthesis path. Both carry the individual notice “Copyright (C) 2010 mbelib Author” and the ISC permission and disclaimer. Full notice and upstream patent text are in `licenses/mbelib-COPYRIGHT.txt` and `licenses/mbelib-PATENT-NOTICE.txt`, also packaged under `app/src/main/assets/licenses/`. [mbelib at the pinned revision](https://github.com/szechyjs/mbelib/tree/9a04ed5c78176a9965f3d43f7aa1b1f5330e771f)

| Copied file under `native/vendor/mbelib` | Upstream SHA-256 | Local SHA-256 and change |
|---|---|---|
| `imbe7200x4400.c` | `da185a5cdcaf2dd2d03a6ea2524bdeea339f97a9d5985efc0fc3a0ad41f172b9` | `b18c36db42aba6ba2efe0553dee698af47734302ec712ea692ed5cfb0e7a51e7` · clamp the upper interpolation index at harmonic 56 |
| `imbe7200x4400_const.h` | `62982451d7c23d3d6d255bf1dff34c4bdcf9c40e0aa04b7f5f40393705924737` | `62982451d7c23d3d6d255bf1dff34c4bdcf9c40e0aa04b7f5f40393705924737` · original quantizer tables |

Host validation compiles external MMDVMHost, DSDcc, YSFGateway and OP25 sources in scratch. The MMDVMHost FICH, payload, convolution, CRC, Hamming, utility and AMBE source files have individual upstream headers. The Golay implementation separately credits Jonathan Naylor and Robert H. Morelos-Zaragoza. The YSF runtime generates its own syndrome table. DSDcc’s field discriminator sample is optional local test input, with no recording-specific redistribution grant established. For revision pins and commands see [YSF verification](tools/ysf/README.md).

## D-STAR DV sources and reference vectors

The existing mbelib copyright and patent notices apply to the optional synthesis targets. Play contains the RF modem, header verification and channel recovery. The host workflow reads the following pinned sources. Hashes identify upstream bytes before any test-only adaptation.

[szechyjs/mbelib](https://github.com/szechyjs/mbelib/tree/9a04ed5c78176a9965f3d43f7aa1b1f5330e771f) at `9a04ed5c78176a9965f3d43f7aa1b1f5330e771f`. ISC.

| Upstream path | SHA-256 | Use |
| --- | --- | --- |
| `ambe3600x2400.c` | `30fc8c891bd0e2971115381d85bda874a5fdf549b295db66dec6f43efcb70ca1` | Verbatim optional Full/plugin source and host oracle. |
| `ambe3600x2400_const.h` | `27dd645e468c3ba1f0d2e420cc784ea5f8850cc973ce4a4f8519c4055c1511a1` | Verbatim parameter tables with copyright notice. |
| `ecc.c` | `ea2dfd7d7b2f00ac640e2b0b215ddcf97425c4a822b74811120c7ae7a7fef88a` | Reference Golay decoding in the host comparison. |
| `mbelib.c` | `f51242d7d23693870af503c7614a886ed6f119c5f215a1841fa81714b7f425ed` | Already vendored locally with the existing deterministic PRNG. Upstream hash shown. |

[f4exb/dsdcc](https://github.com/f4exb/dsdcc/tree/f27b32d2df131ae3a376fe72d3fb880ae1f9ede1) at `f27b32d2df131ae3a376fe72d3fb880ae1f9ede1`. GPL-3.0.

| Upstream path | SHA-256 | Use |
| --- | --- | --- |
| `dstar.cpp` | `d05798c3c51e2b09b2985e5ce489d39fa048f210414ed418f2307e8d65bf1868` | Air schedule dW/dX converted to the permutation in native/dstar/speech.h. Tests use the original matrix schedule. For field replay only, the DSDcc harness preserves nonprintable header and PFCS bytes until verification and observes its CRC-success branch. |
| `samples/Readme.md` | `2fdc57c0fbde5600bfae5a8680499ad1ad4941e3105b8fd0af9cdcfea6c84c3a` | External host capture or accompanying format notes, used in place. No recording is redistributed. |
| `samples/dstar_f1zil_1.dis` | `cd4d34d7ec6a531fe66f9b03966ba05360c2c5f745c38cd4deba6cc21568d400` | External host capture or accompanying format notes, used in place. No recording is redistributed. |
| `samples/dstar_f1zil_2.dis` | `581b496f608122075b0dd22b2ae35efb0e2a5e71e691889b439dbcb3e0161754` | External host capture or accompanying format notes, used in place. No recording is redistributed. |
| `samples/dmr_it_8.dis` | `92c82c2fd682ece25bbba536cd1f02f703058c6b73ccd8c36cab48a2f89af3c9` | External host capture or accompanying format notes, used in place. No recording is redistributed. |
| `samples/dpmr.dis` | `93eb0cd0b5b82c745220fcfbedd0ed8ee47c1024ae20ad7943903193c046a9e9` | External host capture or accompanying format notes, used in place. No recording is redistributed. |
| `samples/ysf_f5zoo.dis` | `a9d12d1ff8c1b35cac32ba9e6f66c3a8d23cfee275fb6d4b60879d5333134ccd` | External host capture or accompanying format notes, used in place. No recording is redistributed. |

[g4klx/MMDVMHost](https://github.com/g4klx/MMDVMHost/tree/94d81993023fe26a56fd4960fd0f94f4c024b31b) at `94d81993023fe26a56fd4960fd0f94f4c024b31b`. GPL-2.0-or-later.

| Upstream path | SHA-256 | Use |
| --- | --- | --- |
| `DStarHeader.cpp` | `689aa931684e07b62009fd5f0714c622c2af1ce7a044eef6fb4d5893f2e9b119` | Host-only RF fields and PFCS producer. |
| `DStarHeader.h` | `1b0dd2d5554ff479788368e59a2a23fdcb6fe95b1547b5cae375ea6265755e70` | Producer declarations. |
| `DStarSlowData.cpp` | `8af83b22eeec171a91945951ef668cc9e673f09d5aebb809d17deb348d20d9ca` | Host-only text producer. |
| `DStarSlowData.h` | `e73c47ffaad816ec38f024adca3109c53ae9de643dfeba0eb4b6f1fae173250c` | Producer declarations. |
| `DStarDefines.h` | `01ec9e392e40ffcf4762eedf313a54a792188aaecbef9872f6072e7c740b2f48` | Reference null AMBE, sync and scrambling values. |
| `CRC.cpp` | `8be49de693f5316cb7cf41f41fc32cf300d93a10693190750cae786c420ca68e` | Reference RF-header checksum. |
| `CRC.h` | `95e7490c7d1f04cd96be9d39598b549b5f7c05c4bd24dd22db355355cb327ca8` | CRC declarations. |

[g4klx/MMDVM](https://github.com/g4klx/MMDVM/tree/1a3b2ec4c4401d699cf7743400ca2c63f67b7289) at `1a3b2ec4c4401d699cf7743400ca2c63f67b7289`. GPL-2.0-or-later.

| Upstream path | SHA-256 | Use |
| --- | --- | --- |
| `DStarTX.cpp` | `0dcc42ac97cce1c7bffa4d5a2e0497d3a2b2c74b6f143757281868eead0bd099` | Host-only header encoder and tables. fixtures.py extracts txHeader and removes its member qualifier. modem_test.cpp uses the firmware Gaussian taps and phase order. |

[g4klx/ircDDBGateway](https://github.com/g4klx/ircDDBGateway/tree/f5ab9f7c93c6f28147b84a8f9667f6cc4c027eaa) at `f5ab9f7c93c6f28147b84a8f9667f6cc4c027eaa`. GPL-2.0.

| Upstream path | SHA-256 | Use |
| --- | --- | --- |
| `Common/SlowDataEncoder.cpp` | `9378863b20070a62cf04ac2047c9b69ed2a123d9144cd7596aa425267e62dfc1` | Consulted for repeat lengths, filler and interleaved slow data. |
| `Common/APRSCollector.cpp` | `4306e3bcc77c3d8c2352c9fcbcbd5b6130f3336201dee9e13f98796b0937196f` | Consulted for GPS-A ASCII CRC coverage including CR. |
| `Common/AudioUnit.cpp` | `bae2125381beaec5a8bd695708edfa1798dd66c1a9b3af0ed54ba9277ea38dc0` | Consulted for voice prompt file framing. |
| `Data/en_GB.ambe` | `0ed9c1317e4e222597d28f293bed91c43b529aefae75dbb2385d69521209a569` | External host test input only. No per-file license notice. Fetch locally from this revision. |

The host harness removes the unused logging include when compiling the MMDVMHost producer and supplies a zero-padded tail byte to the firmware encoder. The two 882-byte binary fixtures contain synthetic routing, silence and slow text. Generated IQ, external voice recordings and reference source trees are excluded from the handoff.
