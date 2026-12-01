# RS41 provenance and licensing

Runtime: original Kotlin implementation of GF arithmetic, Berlekamp–Massey,
Chien search/GF Gaussian correction, NRZ signal/framing, protocol parsing and
state/worker logic. No third-party runtime decoder code copied or linked, and
no new Gradle/native dependency. Existing Zare licensing remains unchanged.

Protocol constants/field layout and interoperability data are documented by
zilog80's rs1729/RS, pinned commit 89b1ea7f3371d99c630f6734c42014d88e667853:
https://github.com/rs1729/RS
See rs41/rs41.txt and demod/mod/rs41mod.c in the complete included source archive.
This is not a claim of an independent clean-room specification.

TEST ONLY: upstream RS repository, published vectors, recordings and oracle
are supplied under its GPL-3.0 LICENSE, copied as vendor/RS-GPL3.txt. The complete
pinned repository source tarball is vendor/RS-89b1ea7.tar.gz; its SHA-256 appears
in the fixture PROVENANCE.json. encode.c links the upstream encoder only in
reproduction tooling. This GPL code/tools/data must NOT enter APK/runtime/assets.
No GPL runtime adoption or project-wide license change is proposed.

Real audio excerpts: first 12 seconds of each pinned rs41/wav recording:
20140717_402MHz.wav and rs41pre_20150802.wav, unchanged mono unsigned 8-bit 48 kHz
sample values. Cropping rewrites only the WAV container length. Original complete
recordings are in the upstream archive. These are actual archived recordings,
not signals received by this user, this phone, or during this implementation.

Synthetic IQ: original local GFSK generator carries the independently published
frames. It is supplemental RF evidence. Oracle comparisons use a separate SciPy
FM frontend and the unmodified external C decoder. Tests do not use the local
RF generator to establish CRC/FEC/layout correctness.

NumPy 2.3.5 / SciPy 1.17.0 are external test-only dependencies, pinned in
requirements-test.txt, not vendored or used on Android. Kotlin/JUnit/compiler
JARs are external development tools, not distributed in this handoff.

Regional/reference sources consulted (no preset inferred):
https://aip.enaire.es/AIP/contenido_AIP/ENR/LE_ENR_5_3_es.html
https://www.ipma.pt/en/enciclopedia/otempo/observacao.superficie/index.html?page=radiosond.xml
https://github.com/projecthorus/radiosonde_auto_rx/wiki
The IPMA page refers to RS92; it is not proof of a current RS41 launch near Porto.
