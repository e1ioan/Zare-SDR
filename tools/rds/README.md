# RDS repair validation against 0.24.7

The original D/C' offset table was wrong in
both the decoder and its local synthetic encoder. Use the independent PiFmRds
fixtures as the conformance regression, not only the local round trip.

```sh
# 45 RDS checks; Java17 + Kotlin2.1.20, no Android SDK required
bash tools/rds/run-rds-host-tests.sh
# Entire core JUnit4 suite; provide the two test jars, and javac17 on PATH
JUNIT_JAR=/path/junit-4.13.2.jar HAMCREST_JAR=/path/hamcrest-core-1.3.jar \
  bash tools/rds/run-core-host-tests.sh
# Optional ECJ_JAR=/path/ecj-3.37.0.jar replaces javac on a JRE-only host.
# Independent shaped/noisy MPX -> CU8 -> actual native WFM -> station, both rates
bash tools/rds/run-independent-native.sh
bash tools/rds/run-native-rds-chain.sh
bash tools/rds/run-native-rds-stress.sh
```

Fixture regeneration (offline, with GCC, Python3, NumPy and SciPy installed):

```sh
python3 tools/rds/generate_independent.py
python3 tools/rds/generate_mpx_fixture.py
python3 tools/rds/generate_stereo_stress.py --out core/src/test/resources/decoders/rds/mpx_weak_stereo.wav --rds-level .015 --stereo-level .6 --noise .005 --rds-shape
python3 tools/rds/generate_stereo_stress.py --out core/src/test/resources/decoders/rds/mpx_weak_stereo_offset.wav --rds-level .015 --stereo-level .55 --noise .008 --ppm 200 --carrier-offset 75 --rds-shape
```

Run current project integration checks: `./gradlew :core:test :app:testFullDebugUnitTest :app:testPlayDebugUnitTest`. See BUILDING.md.
