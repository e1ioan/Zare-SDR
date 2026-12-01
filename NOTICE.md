# Zare licensing and third-party notices

Zare is distributed as a combined application under **GPL-3.0-or-later**.
Copyright (c) 2026 Android SDR contributors. See LICENSE for the full GPLv3
text. You may redistribute and modify Zare under GPL version 3 or, at your
option, any later version. There is no warranty.

Earlier Zare contributions were supplied under MIT. Their original permission
and copyright notice is retained in licenses/Zare-MIT-legacy.txt. This change
does not revoke rights to earlier MIT versions or replace third-party licenses.
Separately licensed vendor/test components below remain under their own terms.
Do not treat the root license as permission to relicense those files.

## Shipped application

| Component | License / provenance | Retained evidence |
| --- | --- | --- |
| Zare Kotlin/C++ receiver, host, UI and protocol code | Zare contributions; earlier MIT notice retained; combined app GPL-3.0-or-later | LICENSE; licenses/Zare-MIT-legacy.txt |
| AIS coherent burst recovery | GPL-3.0-or-later; AIS-catcher PhaseSearchEMA adaptation | licenses/AIS_MSK_RECOVERY.txt; pinned complete upstream source under tools/ais/vendor |
| Adopted Robot36 DSP | 0BSD; Ahmet Inan (2024), BaseMode by Marek Ossowski (2025); xdsopl/robot36 commit 2af2390954aa248725042ba6b1332bbcca68c357 | Source headers and adjacent LICENSE; licenses/Robot36-LICENSE.txt; docs/features/decoders/ROBOT_RECOVERY.md lists adaptations |
| AndroidX/Compose/Room/SQLite, Kotlin/coroutines/serialization, Gson, OkHttp/Okio, Timber, annotations/JSpecify, MapLibre GeoJSON/Turf, Guava ListenableFuture | Apache-2.0; actual selected versions, POM evidence and embedded notices recorded separately | licenses/Apache-2.0.txt; licenses/RUNTIME_DEPENDENCIES.json; licenses/MAVEN-EVIDENCE.txt |
| Orekit 13.1.2 / Hipparchus 4.0.2 satellite propagation runtime | Apache-2.0 | Exact POMs, artifact hashes and embedded notices in licenses/RUNTIME_DEPENDENCIES.json and licenses/MAVEN-EVIDENCE.txt; matching APK license assets |
| MapLibre Native Android OpenGL 13.7.1 | BSD-2-Clause plus its internal native dependencies under their individual terms | MapLibre-LICENSE.md, MapLibre-Android-THIRD-PARTY.md, MapLibre-Core-THIRD-PARTY.md in licenses/ |
| MapLibre gestures 0.0.4 | BSD-2-Clause | Its exact POM and upstream license retained in licenses/ |
| NDK C++ runtime / platform interfaces | LLVM/Android upstream licenses, not project-owned code | licenses/NDK-THIRD-PARTY.txt; Android platform libraries are system components |
| OpenFreeMap / OpenMapTiles / OpenStreetMap basemap | External service/data attribution, not Zare code | licenses/RECEIVED_MAP_NOTICES.md; map attribution remains displayed |

A claim that every decoder is wholly original would be wrong because Robot36
DSP is adopted, and AIS coherent recovery adapts AIS-catcher phase search.
Other decoder handoffs describe new Zare implementations with
protocol layouts/vectors checked against external references; ISM and RS41 are
explicitly not claimed as clean-room specifications. Existing source/header and
fixture review also identifies the AIS-catcher runtime adaptation above.
This is an evidence inventory, not proof that no translated fragment can exist.
The GPL application license permits compatible GPL adoption, but all actual
upstream attribution and corresponding-source obligations still apply.

## Separate test tools and fixtures (not in APK)

| Area | Upstream / terms | Source and notices |
| --- | --- | --- |
| ACARS oracle/recording | acarsdec a417fa27abf8c38b1d31393f0c7e02c83ad901ec; README GPLv2-only, some historical Library GPL v2 headers | Full vendor ZIP and docs/features/decoders/acars/THIRD_PARTY_NOTICES.md; separate executable/test data, never linked with GPLv3 app |
| ADS-B phase recovery | BSD-3-Clause dump1090 phase enhancement, credited to Oliver Jowett | licenses/ADSB_PHASE_LICENSE.txt |
| ADS-B oracle | antirez/dump1090 efe64db3c6ba1520291331628a33c1e208e851a6; BSD-3-Clause | tools/adsb/NOTICE.md and complete source archive |
| AIS | AIS-catcher and gr-ais GPL-3.0-or-later; pyais MIT | tools/ais/NOTICE.md and vendor sources/licenses |
| APRS | Dire Wolf 1.7 GPL-2.0-or-later; locally authored payloads/fixtures CC0 | tools/aprs/NOTICE.md and vendor source |
| RS41 | rs1729/RS GPL-3.0; source, public recordings and test vectors | tools/rs41/NOTICE.md and complete vendor source |
| ISM oracle | rtl_433 GPL-2.0-or-later | tools/ism/NOTICE.md and complete pinned source |
| ISM external recordings | No explicit redistribution license identified; attribution alone is insufficient | Excluded from publication ZIP, including derived CU8; optional hash-pinned local fetch via tools/publication/fetch_optional_ism.py |
| RDS | PiFmRds GPL-3.0-or-later and supplemental local fixtures | tools/rds/THIRD_PARTY_NOTICE.md and retained encoder sources/license |
| SSTV fixture encoders | SSTVEncoder2 Apache-2.0; PySSTV MIT | tools/robot-fixtures, martin-scottie-fixtures, extra-sstv-fixtures and core/src/test/resources/decoders/pysstv/LICENSE |
| Host development tools | JDK, Gradle, Kotlin compiler, JUnit, ECJ, Hamcrest, NumPy/SciPy/Pillow under their own licenses | Not copied into APK; test-specific manifests/notices retain pins |

Older handoff notices that say the application remains MIT describe the baseline
at that time. This notice records the current combined application policy; their
upstream copyrights and licenses remain intact. GPLv2-only ACARS tools remain
separate test executables in a source aggregate, not linked runtime modules.

## Future USB backend

0.35.4 bundles librtlsdr 2.0.2 and libusb 1.0.27. Full pinned sources, original archives, hashes and the Android adaptation are in native/. Copies of their GPL-2.0-or-later and LGPL-2.1-or-later terms accompany the APK. Stage 3 must pin exact revisions,
verify every included file, retain their licenses (typically GPL-2.0-or-later for
librtlsdr and LGPL-2.1-or-later for libusb), mark Android changes and provide the
actual corresponding source/build scripts. Do not imply driver licensing or
hardware support has been completed by changing Zare's root license.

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

AIS runtime coherent burst phase-search recovery adapts AIS-catcher PhaseSearchEMA,
Copyright (c) 2021–2026 jvde.github@gmail.com, GPL-3.0-or-later. See
licenses/AIS_MSK_RECOVERY.txt and the pinned complete upstream source in tools/ais/vendor.

## Optional online aircraft identity

Aircraft identity lookup: adsbdb.com; aircraft data courtesy of PlaneBase.
Aircraft thumbnails: Airport-Data.com, with the photographer credited in the
aircraft detail view and a link to the original photo. These are optional
network services, not bundled databases or new runtime SDKs. No route data or
online positions are requested. See THIRD_PARTY.md and PRIVACY.md.

## M17 speech

Codec 2 1.2.0 by David Rowe and contributors provides M17 speech in libsdr_m17_speech.so. KISS FFT is by Mark Borgerding. See Codec2-speech-NOTICE.md, Codec2-speech-LGPL-2.1.txt and Codec2-speech-KISS-FFT.txt in the licenses directory.

## YSF speech

Yaesu System Fusion DN and VW reception uses mbelib revision 9a04ed5c78176a9965f3d43f7aa1b1f5330e771f. The added files imbe7200x4400.c and imbe7200x4400_const.h each carry Copyright (C) 2010 mbelib Author, ISC. Zare bounds the harmonic interpolation endpoint in imbe7200x4400.c. See mbelib-COPYRIGHT.txt and mbelib-PATENT-NOTICE.txt in the licenses directory.
