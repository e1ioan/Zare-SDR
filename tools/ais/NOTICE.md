# AIS implementation, test licenses and provenance

Runtime channelization is shared native DSP. The original Kotlin framing/parser
remain, with an added bounded native coherent recovery stage. Its phase-search
method adapts AIS-catcher PhaseSearchEMA under GPL-3.0-or-later; see
licenses/AIS_MSK_RECOVERY.txt. No standalone oracle binary or gr-ais/pyais code is
linked into the app. Zare's project license governs the integration.

Pinned independent test tools (full source included, not APK assets):

| Tool | Pin | Use | License |
|---|---|---|---|
| AIS-catcher |42e3c297bc57e5487876331f2a5117650b511e26|Independent CU8-to-NMEA/fields decoder oracle|GPL-3.0-or-later|
| gr-ais |6e90aea2e4773be525b9d2e6b33260a95bd51bc9|Unmodified HDLC,CRC,NRZI helper functions|GPL-3.0-or-later|
| pyais |2.13.3 source distribution|Independent field encoder and message parser|MIT|

AIS-catcher headers specify GPL3-or-later; root GPL3 text included separately.
gr-ais has per-file SPDX GPL-3.0-or-later headers, including qa_common.py. This
upstream revision does not carry a root COPYING file; a complete GPL3 text is
supplied separately as GR-AIS-GPL3-TEXT.txt, without changing the source archive.
pyais license is included and retained in its full source distribution. Upstream
archives preserve their other applicable per-file notices. SHA256 archive pins
are verified by reproduce.py before extraction/execution. Source archive hashes:

- AIS-catcher:903f3546ced68e9a393363e0489965cc8007d075a038ea9bd7069c25719d4a09
- gr-ais:2c00844f492b8abb371853ba8a67e18c8493907d8363febe51dd9869fda23164
- pyais:97d1e393aaebc290cbabe34b2f3e89171991529df9a39cf8f5b41c0dfc959a08

Relevant upstream sources:
https://github.com/jvde-github/AIS-catcher/tree/42e3c297bc57e5487876331f2a5117650b511e26
https://github.com/bistromath/gr-ais/tree/6e90aea2e4773be525b9d2e6b33260a95bd51bc9
https://pypi.org/project/pyais/2.13.3/

make_fixtures.py extracts ONLY the exact pinned gr-ais framing helper definitions
via AST (no GNU Radio import); helper SHA256 is checked. Its GNU Radio GMSK
modulator is not executed. Our supplementary Gaussian BT0.4/h0.5 modulator and
rational IQ rate conversion are ORIGINAL test tooling. Crucially, the resulting
IQ must also decode to the exact channel/payload set using independent
AIS-catcher, not merely our own receiver. pyais provides field layouts, wire
expectations and NMEA armoring independent of Kotlin. Matching a local roundtrip
alone is not conformance evidence.

All CU8 fixtures are SYNTHETIC (no off-air/live/private captures), centered at
162MHz, exact rates1.024/2.048MS/s, original capture UTC UNKNOWN. Source generation
includes finite transmitter Gaussian filter tails and quiet channel intervals;
engine EOF never pads/duplicates. Oracle rxtime/rxuxtime execution wall clocks
are removed from stored expectations; they are not capture timestamps. Other
oracle fields/NMEA remain unchanged. Hashes/byte counts/formats/source rates are
recorded in core/src/test/resources/decoders/ais/PROVENANCE.json. Only-A/B vectors
are separate from concurrent dual-channel captures. Impaired fixture adds350Hz
carrier offset,150ppm sample-clock error,AWGN and unequal channel amplitudes.

Fixture payloads/field inputs are original Zare test data (MIT); IQ generation
uses GPL test helper functions, so treat generated fixtures and this oracle
workflow as GPL-3.0-or-later test material. No fixture/tool inclusion changes the
application runtime license or authorizes adopting a GPL runtime core. New
runtime adoption requires separate integration/license review.

Primary specification reference: ITU-R M.1371-5 (2014). Direct PDF download from
ITU was blocked in this environment; no claim that a local PDF was read. Class-A position/static field tables from the US Coast Guard Navigation Center
(attributed there to M.1371-5) were consulted instead. The class-B reference is
also listed; direct retrieval of that page was403, so class-B coverage here
relies on pinned independent encoders/decoders, limited known vectors and the
explicitly declared subset rather than a claim of full specification review:
https://www.navcen.uscg.gov/ais-messages
https://www.navcen.uscg.gov/ais-class-a-reports
https://www.navcen.uscg.gov/ais-class-a-static-voyage-message-5
https://www.navcen.uscg.gov/ais-class-b-reports

This is an explicit limited subset, not certification or full ITU conformance.
See CONTRACT.md for supported radio lengths/fields, unavailable values, entity
kinds and non-octet/unsupported variants. Auxiliary 98-prefix MMSI tests use the
same30bits that ordinary class-B encoders expose as dimensions; those widths are
filled with the independent expected mothership MMSI, then checked against the
specification interpretation. This is called out rather than claiming pyais
understands auxiliary semantics that its encoder does not expose directly.

The published gr-ais REFERENCE_SENTENCE position report is additionally tested
as an externally sourced wire/NMEA vector (MMSI477553000); it is not relabelled
as an off-air capture made by this session.
