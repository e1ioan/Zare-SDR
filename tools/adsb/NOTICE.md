# Dependencies and provenance

Runtime: original Kotlin receiver/parser/state code plus a limited adaptation
of dump1090's sampling-phase enhancement algorithm, credited to Oliver Jowett,
in app/src/main/cpp/adsb_frontend.cpp. The adaptation is BSD-3-Clause. Its complete
notice is in licenses/ADSB_PHASE_LICENSE.txt and the matching APK license asset.
There is no new linked build dependency. Existing PacketApi/IqPacketApi apply.

Test-only dump1090: antirez/dump1090 commit
`efe64db3c6ba1520291331628a33c1e208e851a6`, BSD-3-Clause. The complete upstream
source archive and license are in vendor/ with SHA-256 in PIN.json. oracle.c
includes upstream unchanged and links only retained file/decoder sections.
The local rtl-sdr.h declares unused USB interfaces only; no RTL library or device
is required. No oracle source, fixture or tool belongs in APK assets/runtime.

External published frame examples and expected fields are from Junzi Sun,
The 1090 Megahertz Riddle (second edition):
- https://mode-s.org/1090mhz/content/ads-b/2-identification.html
- https://mode-s.org/1090mhz/content/ads-b/3-airborne-position.html
- https://mode-s.org/1090mhz/content/ads-b/5-airborne-velocity.html
- https://mode-s.org/1090mhz/content/mode-s/3-surveillance.html

Only the short protocol wire examples are reproduced as interoperability data;
no book prose, illustrations or implementation is copied. The generator is
supplemental. dump1090 validates RF recovery independently; the book's published
coordinates/velocity provide independently stated numerical expectations.

RF fixtures are locally synthesized from these frames, NOT real aircraft
recordings. Source rate, format, impairments and SHA-256 are in PROVENANCE.json.
ORACLE.json records oracle commit, correction setting and comparison results.
SciPy/NumPy are test-only for rational 125/128 conversion to the original oracle's
required exact 2 MHz input. They are not part of the runtime or copied into the
handoff. requirements-test.txt pins the versions used. Kotlin/JUnit/compiler
jars and Java tooling remain external development dependencies, never APK data.
