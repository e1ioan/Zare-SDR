# Offline pointing references

The app needs no first-use download, JPL kernel, EOP file, Astropy or Python runtime.
`ReferenceSky` uses the pinned, byte-unmodified Astronomy Engine Kotlin source v2.1.19
(Don Cross, MIT). It is named `AstronomyEngineReference.kt` to preserve the repository's
frozen-reference formatting exclusion. Orekit and the isolated SGP4 time context are unchanged.
`provenance.json` pins its upstream URL/commit and source/license sizes and SHA-256 values.

The 21-row HYG v4.1 subset includes Polaris and 20 named bright stars. David Nash/Astronexus
publishes HYG under CC BY-SA 4.0. The subset selects HIP identity, English name, J2000 RA/Dec,
magnitude and proper motion (pmRA·cosDec, pmDec, mas/year); it remains CC BY-SA 4.0. Original
source URL/commit and subset SHA are pinned in `provenance.json`. Attribution and license
links are in `licenses/Pointing-stars-CC-BY-SA-4.0.txt` and APK assets. The application code
retains its existing licenses; the dataset has a separate notice.

## Independent oracle and reproduction

The fixed fixture is `core/src/test/resources/satellite/pointing/sky-astropy.csv`.
It contains 280 observer-relative airless az/el states: Sun, Moon and all 21 catalogue stars
at three dates (2000, 2026, 2050), four WGS84 sites (Porto, Sydney, equator and Tromsø), plus
four explicit Moon near-horizon instants. The horizon states expose the roughly degree-scale
error from omitting Moon parallax. Polaris is also checked approximately against latitude;
it is not substituted with an exact pole direction. Reference RA/Dec frames are ICRS/J2000;
Astropy applies proper motion and the observer/date conversion independently of the engine.

Generated with Python 3.12.14, Astropy 8.0.2 (BSD-3-Clause), pyerfa 2.0.1.5 (BSD-3-Clause)
and pinned dependencies in `requirements-reference.txt`. Astropy `get_body` uses its built-in
ERFA ephemeris, not Astronomy Engine. IERS downloads are disabled; UT1−UTC is explicitly 0 s,
UTC input, WGS84 height, pressure 0 hPa (no atmospheric refraction). Bundled IERS polar-motion
tables are used where available; out-of-table values are accepted under the comparison
tolerance. Stars are placed at 1000 pc with zero radial velocity to approximate this app's
omitted stellar parallax/perspective corrections. All warnings are suppressed only in the
offline generator; production and fixed-fixture tests retain their validity gates.

From the project root, in a Python 3.12 environment:

```bash
python3 -m pip install -r tools/satellite/pointing/requirements-reference.txt
python3 tools/satellite/pointing/generate_references.py
./gradlew :core:test --tests '*satellite.pointing.*'
```

Installing the oracle's dependencies may require network; generation and fixture tests
do not. Check the generated fixture SHA against `provenance.json`. The numeric output fixture
is dedicated to CC0-1.0; its HYG input keeps the license above. No Astropy/ERFA source or
third-party astronomical test data is shipped in the app.

## Accuracy scope

Supported app reference dates are 2000–2050 inclusive. The fixed tests use **0.1° total
unit-vector angular separation**, robust at north wrap and zenith. Measured maximum across
these 280 cases was **0.005820959661491123°**. The range is an explicitly sampled comparison
envelope, not proof at every instant or an estimate of phone sensor accuracy. Engine Delta-T
and UTC≈UT1 conventions, simplified stellar proper motion, omitted annual stellar aberration,
parallax and perspective acceleration stay within the selected tolerance for these tests.
No atmospheric refraction, terrain horizon, daylight/cloud visibility or magnetic accuracy
is promised. Calibration accepts celestial elevations 10–75° and warns below 15°.

Core/Android regression commands and device acceptance are documented in
Source provenance/license hashes can be checked with ordinary SHA-256
tools; frozen engine code must not be mechanically reformatted.
