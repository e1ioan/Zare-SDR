# APRS test dependencies and references

No new runtime library/dependency is adopted. New Kotlin engine/framing/parser
code and test wrappers follow the baseline repository MIT license. No Dire Wolf
modem/parser implementation was copied into Kotlin or linked into core/app.

Test-only oracle: Dire Wolf tag 1.7, exact git commit
`de293a1f2526ec6639fe31fa411bd4f2319ecdf4`.
https://github.com/wb2osz/direwolf/tree/de293a1f2526ec6639fe31fa411bd4f2319ecdf4

Full unmodified source is bundled as vendor/direwolf-1.7-test-source.tar.gz
(SHA256 edb537220f7d9718cee92a3236c18921fbf10a39789d7b8a358442f198dcd46b).
Dire Wolf is GPL-2.0-or-later. See the included LICENSE and per-file headers;
the archive preserves upstream external-library license notices as well. We
compile gen_packets and a tiny wire-reference driver outside the application.
No external compiled executables or GPL runtime sources enter the Android APK.

The AFSK recovery update is independently authored Kotlin. The bounded use of
tone-level slicing and sampling-phase diversity follows standard receiver DSP
practice; Dire Wolf's demod_afsk.c discussion of unequal tone levels was consulted
as a reference, not translated or linked into the application. The existing
Dire Wolf 1.7 test source/encoder remains the external oracle. AfskRecoveryTest
applies a deterministic 0.8-gain, 0.375 ms delayed audio path to the public
Dire Wolf fixtures and checks all received bytes against the unchanged oracle
wire data. No private IQ, audio, coordinates or new binary fixture is bundled.
A future choice to adopt Dire Wolf runtime code needs separate license review;
this test inclusion does NOT change the application license.

The locally authored packet texts, expectations and generated signal fixtures
are dedicated CC0-1.0. Signal fixtures are externally SYNTHESIZED, not off-air.
No third-party off-air/private recordings are included. The independent oracle
makes both audio and address/FCS bytes; test-only local HDLC stuffing is
supplemental. NFM RF synthesis/clock drift/noise injection are also supplemental,
not independent replacement oracles. Input fixture hashes/format/rates/unknown
RF metadata are in core/src/test/resources/decoders/aprs/PROVENANCE.json.

Primary protocol sources consulted (not redistributed):

- APRS101.PDF, APRS Protocol Version 1.0 / Document 1.0.1, 29 August 2000,
  chapters on positions, messages and status; example 4903.50N/07201.75W.
  https://www.aprs.org/doc/APRS101.PDF
  SHA256 78a72618c788b8b7f8369004884018f9b02f990069ff67915bb1e30738b1da01
- AX.25 Link Access Protocol Version 2.2, revision July 1998, framing/address/FCS.
  https://files.tapr.org/tech_docs/AX25/AX25.2.2.pdf
  SHA256 af2070954468ef6498143ababf9beaf5d72b683ef82491dd7eb8e3670b29475c

CRC check-vector 123456789 -> final CRC 906E is an additional conventional
CRC-16/X-25 check, not the only conformance evidence.

Reproduction dependencies: Python3 (tar extraction filter support), GCC/G++,
NumPy for supplemental native IQ synthesis; JDK17, Kotlin2.1.20,
JUnit4.13.2/Hamcrest1.3 for portable tests, project Gradle8.11.1 for full checks.
Dependency discovery uses local caches, no hidden network download. No new
root build dependency/file is changed. The binary source bundle contains no
local signing keys, caches or our generated build products.
