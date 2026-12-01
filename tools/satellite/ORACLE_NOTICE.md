# Independent satellite test provenance

Runtime propagation uses **Orekit 13.1.2**, Apache-2.0, with Hipparchus 4.0.2.
Runtime license/POM/embedded-notice evidence is in licenses/ and packaged license assets.
No predict4java or aholinch implementation is in the application.

`core/src/test/resources/satellite/vallado.json` contains 30 numerical verification
states for six objects, selected from the published Vallado/CSSI verification set:
https://celestrak.org/publications/AIAA/2006-6753/ . Units in that fixture are km,
km/s and minutes from the element epoch. Cases cover SGP4, deep-space and resonances.

Pinned retrieval of the published files: aholinch/sgp4 commit
`552cb1489a52c3023ae70cb6c7e239e84c5950fe`, data/SGP4-VER.TLE and data/tcppver.out.
That mirror is Unlicense; the original CSSI permission notice asks for provenance links:
https://celestrak.org/publications/AIAA/2006-6753/faq.php . These are test-only facts;
no upstream implementation is bundled in the runtime.

`skyfield.json` and `geo.json` were generated independently with **Skyfield 1.53**
(MIT) and **python-sgp4 2.25** (MIT), using builtin time-scale data, no network data,
the same published orbit, and a WGS84 observer at 41.1579 N, -8.6291 E, 100 m.
The GEO observer subpoint comes from Skyfield, not the implementation under test.
`make_oracle.py SOURCE_DIRECTORY` reproduces Vallado and Skyfield fixtures. GEO
fixture uses published object 24208 and Skyfield's WGS84 subpoint at its epoch.

The drifting SSTV RF fixture derives locally from the existing independently generated
Robot36 WAV under core/src/test/resources/decoders/. Its original fixture notice remains
authoritative. Generated RF/PCM, test jars and build outputs are intentionally not delivered.
The standalone check uses the actual pool, VFO, DecoderHost rate converter and SstvDecoder.
