# Reproduce APRS first increment

From AndroidSDR root:

```sh
python3 tools/aprs/make_reference.py
python3 tools/aprs/run_portable_tests.py
```

Set JAVA_HOME to JDK17. The portable runner discovers existing Maven artifacts
in GRADLE_USER_HOME or ~/.gradle. KOTLIN_COMPILER_CP/APRS_TEST_CP can override
cache discovery. See its docstring for exact versions. Missing dependencies are
reported, not silently downloaded or counted as a skipped/pass test.

make_reference builds the INCLUDED unmodified pinned Dire Wolf source in a
temporary directory. An optional --source checkout must match the pin and have
no tracked edits. No newline is sent inside an encoded packet: upstream
`gen_packets` preserves stdin line endings as payload. Each packet is submitted
separately without a newline; original encoder PCM blocks are concatenated into
one WAV. No modulation/framing is implemented by this Python wrapper.

Expected wire bytes come from upstream ax25_from_text/ax25_pack/fcs_calc via
reference_wire.c, independently of Kotlin. Sources/destinations/path/SSID/PID,
raw information, FCS and supported parsed fields are asserted. Four external
WAVs cover 44.1/48/64 kHz and 25 Hz tone offset. All contain eight frames.
Supplemental native synthesis uses those independent 64k samples, FM/CU8 at
1.024/2.048 MS/s, existing unmodified NFM DSP and 64k PCM back into the same
Kotlin engine. This is synthetic chain evidence, NOT off-air/phone acceptance.
No RF samples beyond the original audio duration or completion silence added.

Fixture metadata/hashes are written last to PROVENANCE.json. PDFs are referenced
with hashes in NOTICE.md; copyright PDFs are not redistributed. Full upstream
source/licenses are bundled separately in vendor; they are test-only.

Project checks (if toolchain + original signing key exist):

```sh
python3 tools/run_android_build.py --offline \
  :core:test :app:testFullDebugUnitTest :app:testPlayDebugUnitTest
```

Portable tests require no private signing key. Use BUILDING.md for the app and
native integration checks; record actual outcomes separately.
