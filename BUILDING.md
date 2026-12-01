# Building Zare

## Standard Android build

Use JDK 17, Android SDK Platform 36, Build Tools 36.0.0, NDK 28.2.13676358 and
CMake 3.22.1. Gradle 8.11.1 is supplied through the SHA-pinned wrapper; Android
Gradle Plugin 8.10.1 and Kotlin plugin 2.1.20 are declared in build.gradle.kts.
Resolved runtime versions can differ from plugin versions; the actual inventory
is licenses/RUNTIME_DEPENDENCIES.json. First build needs Google/Maven Central
and the Gradle distribution; later offline builds require populated caches.

Set JAVA_HOME and ANDROID_HOME (or local.properties sdk.dir), then:

```sh
./gradlew :app:assembleFullDebug :app:assemblePlayDebug :app:lintFullDebug :app:lintPlayDebug
```

The debug APK is under `app/build/outputs/apk/debug/`. It contains arm64-v8a and x86_64 and requires API 26 or later.
No third-party SDR SDK/native source download is required. The built-in backend supports qualified RTL USB, RSP1A and RSP1B sources.
The external Android SDR Driver is optional for RTL; replay/test sources need no dongle.
This describes a repeatable source build, not a verified byte-identical build.

The public source deliberately excludes signing keys. A fresh clone uses the
Android tooling's local debug key, so it cannot update an existing signed test
installation. Existing development: restore the privately held signing/debug.keystore
before building and never replace it silently. Keep release keys private; configure
public release signing separately. Do not commit keystores, local.properties or
build/cache directories.

## Tests and optional ISM recordings

Some ISM regression tests require external recordings that have no explicit
redistribution license. They are excluded from the publication ZIP. To fetch
pinned originals for local testing and regenerate their derivatives:

```sh
python3 tools/publication/fetch_optional_ism.py --download
python3 -m pip install -r tools/ism/requirements-test.txt
python3 tools/ism/reproduce.py
./gradlew :core:test :app:testFullDebugUnitTest :app:testPlayDebugUnitTest
```

The reproduction step needs Python 3.12+, NumPy/SciPy, CMake and a C/C++ compiler.
Downloading for testing is not a grant to redistribute those recordings.
Without these fixtures the APK can still build; the complete regression suite
will correctly fail on missing fixtures rather than silently skip them.
For other independent oracle checks see the decoder-specific tools/notices.

## Host baseline and audio checks

```sh
python3 tools/performance/run_baseline.py --output /absolute/path/out
```

Requires Java 17 on PATH, gcc/g++, Python and cached Gradle Maven dependencies
for the ADS-B runner. ACARS downloads its SHA-pinned test-only jars on first run;
--acars-deps points to a prepopulated cache. Runs are sequential to avoid benchmark
contention. Output records actual host/tool/source fingerprints and raw logs.
Nothing here substitutes for Android phone measurements.

## Focus + context receiver plots

Run the pure RF projection, finite-peak reduction and full-history timing checks, then
the Android gesture, backup, plot and integrated Signal ID picker regressions:

```sh
./gradlew :core:test --tests '*FrequencyProjectionTest' --tests '*FrequencyViewportTest' \
  --tests '*ProjectedWaterfallTest' --tests '*WaterfallHistoryTest' --tests '*SmoothPlotRenderingTest' \
  --tests '*SignalPeakSnapTest' \
  --tests '*WaterfallPaletteTest' --tests '*DisplayLevelsTest' --tests '*CenteredTuningTest' \
  --tests '*SignalTargetProjectionRegressionTest' --tests '*SignalTargetTest'
./gradlew :app:testFullDebugUnitTest --tests '*GraphGesturesTest' \
  --tests '*DisplayPreferencesTest' --tests '*BackupStoreTest' \
  --tests '*CompleteBackupTest' --tests '*SelectiveRestoreTest' \
  --tests '*TuningGestureActionsTest' --tests '*FlankSignalSnapTest' --tests '*WaterfallAppearanceTest' \
  --tests '*ReceiverPlotScaleTest' --tests '*SignalTargetUiTest' \
  --tests '*SignalTargetProjectionRegressionTest' --tests '*BandRegionUiTest' :app:compilePlayDebugKotlin
```

`ProjectedWaterfallTest.hostRendererTiming` prints fixed-geometry/new-row and forced-remap
p50/p95 and counts above 16.67 ms for synthetic 2,048×192 history at 8.192 MS/s and 1,080 px.
This times the core renderer only, not Android canvas, frame scheduling or RF CPU/drop
behavior. Compare off/on over the same live scene on the Pixel 9a.

## Dependency inventory and publication source

```sh
./gradlew :app:publicationInventory -I tools/publication/runtime-inventory.init.gradle
python3 tools/publication/inventory.py
python3 tools/publication/package_source.py /absolute/path/Zare-source.zip
```

The inventory reads the release runtime artifacts and cached exact POMs,
retaining hashes, license metadata and embedded notices. Refresh it after dependency
changes; inspect missing/changed licenses. Use package_source.py on an audited clean source tree. It excludes private keys,
caches, local guides, release outputs, validation receipts and unlicensed ISM recording
bytes and their CU8 derivatives. The Windows kit builds from an isolated Git commit.

Publish each APK with matching source, license, notices and complete build scripts.
Separate test-oracle source archives retain their upstream licenses; do not move
GPLv2-only oracle code into the GPLv3 runtime. Before bundling future USB libraries,
include their exact corresponding source and Android patches too.

Optional components can be left out of a build and its matching source:
`python3 tools/components/components.py remove ID` reduces a scratch copy in place (see
[tools/components/README.md](tools/components/README.md)). The Windows kit offers them as
opt-outs before tests, so tests, APKs and the published source all use the same reduced tree.

Hosted recovery only: tools/run_android_build.py discovers the host's proxy/toolchain
and requires the matching development signing key. Normal builds do not use it.

## Native ACARS comparison on a host JVM

With JDK 17 and g++ installed, build the portable JNI library and run the
independent oracle checks plus native/portable channel-bank comparison.

```sh
mkdir -p /tmp/zare-native-acars
g++ -std=c++17 -O3 -ffp-contract=off -shared -fPIC \
  -I"$JAVA_HOME/include" -I"$JAVA_HOME/include/linux" \
  app/src/main/cpp/acars_frontend.cpp -o /tmp/zare-native-acars/libsdr_acars.so
python3 tools/acars/run_tests.py --native-lib /tmp/zare-native-acars
```

Run timing comparisons sequentially, after other builds finish. Native and
portable results must retain payload, channel, sample clocks and gap/reset
behavior. Phone CPU/thermal acceptance is assessed with Android diagnostics.

## Shared IQ rate declarations

`native/common/input_rates.def` is authoritative for the VFO/ACARS and pooled packet
rate registries. Each entry declares Hz and existing legacy-byte/pool-packet qualification
flags; hardware capability advertisement remains with the backend. Preserve those flags
unless the new rate has the required consumer tests. Native C++ includes this declaration;
Kotlin uses its checked-in generated projection for standalone source-based host tools.
After changing the declaration run `./gradlew :core:generateIqRateRegistry` and include the
updated projection. Every core build verifies it is current; do not hand-edit the projection.

Path selection uses branch-rate divisibility, independently of qualification. ACARS derives
an exact-divisor CIC factor and immutable shared FIR/interpolation profile from the input
rate. Construction prebuilds profiles; retune/reset/processing does not allocate plans.
Original sample coordinates, fractional schedules and filter-delay corrections use rate
properties rather than a special 2 MHz clock. New device and rate declarations require separate qualification.

Run focused rate-plan checks:

```sh
./gradlew :core:test --tests '*IqRatePlanTest'
```

The optional rate-conversion comparison runner accepts a separately retained
reference source tree for exact-output comparisons. Host fixtures do not declare
new hardware qualification. Test original-sample positions, irregular splits,
resets, bounded allocation-free work and sanitizers where supported.

## R8 builds

The ADS-B native scanner resolves `NativeAdsbFrontend.accept(byte[], long, long)` by
name. Preserve its explicit member keep rule as well as the JNI entry-point rules; verify
the callback remains in the minified APK after changing shrinking rules.

Debug and release builds enable R8 and Android resource shrinking. app/proguard-rules.pro
retains the specific Orekit SGP4/SDP4 path, localized error enum, existing Gson model fields
and JNI names. Do not replace these with a keep-all rule for Orekit. Its javac-only compiler
plugin service is excluded and checkdiscard verifies that plugin is removed.

For a deliberate same-source measurement use -PzareMinify=false versus -PzareMinify=true.
Keep the ABI set and signing mode identical. Clear only generated packageDebug outputs/state
between builds (the selected variant’s incremental packaging and APK output directories),
or use clean builds: incremental ZIP packaging can retain freed entry space and give a false
size result. For unsigned comparison builds, use a temporary Gradle init script to set debug.signingConfig=null. Distributable updates require the matching signing key.

## Channel recall and favorites scanning

`ChannelRecall` owns saved-channel resolution, capability/decoder validation, temporary
protected-key preparation and decoder application. Activity and service scan hosts supply
presentation or acquisition effects through `ChannelRecallHost`; scanning does not retain
Activity callbacks. Key bytes are assigned and wiped inside cancellation-safe preparation.

`SdrSource.freshSource()` optionally returns an unopened instance for the same device or
endpoint. Built-in RTL, RSP and RTL-TCP implement it. It does not open USB or request a
permission, and the old acquisition/audio workers must finish before the new source starts.
Device identity/grant validation remains with each backend. No pool or legacy fallback is
introduced. A backend without this factory is skipped visibly for a saved rate change.

Run `:app:testFullDebugUnitTest` and `:app:testPlayDebugUnitTest` for the scanner/recall policy and coroutine-owner checks.
Signal observations originate only inside the existing current VFO delivery gate and retain
source/generation/revision/epoch, center/offset and receiver settings. The scanner watches
them only while active. Radio/decoder commands outside the scanner's synchronous authorized
scope cancel the session; the independent user lock is retained across source reopening.

## Store builds

Release builds include the same supported receiver backends and hardware safety
limits as debug builds. Release builds are optimized, resource-shrunk and non-debuggable.

```sh
./gradlew :app:assembleFullRelease :app:assemblePlayRelease :app:bundlePlayRelease :voice-plugin:assembleRelease
```

Without signing configuration these produce unsigned artifacts under the corresponding
module's `build/outputs/apk/` and `build/outputs/bundle/` directories. Configure
a privately backed-up production/upload keystore using these environment variables
before the build (never commit keys or passwords):

- ZARE_RELEASE_STORE_FILE: absolute path to the keystore.
- ZARE_RELEASE_STORE_PASSWORD: keystore password.
- ZARE_RELEASE_KEY_ALIAS: signing alias.
- ZARE_RELEASE_KEY_PASSWORD: key password.

When the store path is set, all other values are required. Google Play requires
production signing; the existing debug certificate is only for test updates.
Distributed test APKs use the optimized release variant signed with the existing
test certificate, preserving updates from prior test installations. A Play AAB must
be signed with the existing upload key before delivery; an unsigned AAB is not ready
for upload.
Keep the mapping for each minified distributed binary from `app/build/outputs/mapping/<variant>/mapping.txt`.
Full and Play both retain DMR data and key handling. Full includes mbelib. Play uses a separately installed, signer-verified codec service. The default plugin fingerprint pins the permanent GitHub release certificate. Override it for local testing via `-PzareVoicePluginCert=<64-hex>`. Zare Voice defaults to the confirmed Play **app signing** SHA-256 fingerprints. Verify any additional older-device Play signer before adding it. Override the client list with `-PzareVoiceClientCert=<64-hex>` (comma-separated for multiple fingerprints), for example with the signer of the sideloaded Play test APK. Explicit empty values disable pairing. Full and Zare Voice share the permanent GitHub release signing key, backed up privately; their unsigned APKs are signed after building. The AAB uses the separate existing Play upload key.

To verify the packaged files, run

```sh
python3 tools/voice/check_distribution.py FULL.apk PLAY.apk VOICE.apk PLAY.aab
bash tools/voice/run_codec_contract.sh /tmp/zare-voice-check
```

CI can use `bash tools/voice/run_distribution_validation.sh` in a clean checkout to build and check all three packages, both receiver test suites and the host codec contract.

Before publishing: phone-smoke the release variant (including USB/RTL/RSP,
DMR/ADS-B callback paths, satellite calculation and saved state), configure
Play App Signing/upload key, and complete the store listing, privacy-policy URL,
Data safety/content declarations and required artwork. These are not established
by a successful host build. Do not describe the unsigned bundle as upload-ready.

On a memory-constrained builder, run release Kotlin compilation, native compilation,
R8 optimization and lint/package phases separately. Keep the same sufficient heap for
:minifyReleaseWithR8 and subsequent packaging; changing that limit can rerun R8. Lint also needs
adequate metaspace. Do not disable optimization or lint to work around host limits.

## Public repository and privacy policy

The public repository is https://github.com/e1ioan/Zare-SDR. Start from the clean
publication source ZIP, extracted outside the private working tree. Upload its
contents (the folder containing gradlew), not the outer ZIP folder. For a new repository, initialize fresh public history; for an existing public
repository, commit the cleaned contents normally and preserve its history. Do not
force-push the private integration history or upload the private working directory,
its .git directory, signing backup, local.properties, build outputs or local captures.
Keep the synthetic/licensed fixtures and their NOTICE files; they are needed for tests.
The publication archive excludes optional recordings without redistribution permission.

PRIVACY.md is the canonical policy. To update its website and offline About copy:

```sh
python3 tools/publication/render_privacy.py
python3 tools/publication/render_privacy.py --check
```

The renderer produces root privacy.html and app/src/main/assets/privacy.txt.
Commit all three together. The HTML is a standalone page with no external assets,
scripts or analytics. About → Privacy policy reads the bundled text without a browser
or network. Keep disclosures synchronized with actual app behavior and SDK changes.

After uploading the repository, enable Settings → Pages → Deploy from a branch,
choose main (or the actual default branch), and / (root). Once deployment succeeds,
open https://e1ioan.github.io/Zare-SDR/privacy.html without signing in and use that
URL in Play Console. It is a planned URL until Pages is enabled; a downloaded HTML
file or raw Markdown attachment is not the published policy webpage.

Before publication, retain exact matching source and R8 mappings, and complete the
app store's current testing, policy and distribution requirements. Keep signing material
private. Confirm externally hosted pages and store settings independently of a source build.

### SSTV integration checks

Run the focused Kotlin/coordinator suite with
`:core:test --tests '*RobotSstvTest' --tests '*PdSstvTest' --tests '*ExtraSstvTest'`.
The production Java frontend also has bounded generated VIS/Robot controls under
`tools/sstv/run_robot_vis_checks.py`; see that directory's README for the optional
private recording check. Generated media and private captures stay outside the source tree.
App regressions run with `:app:testFullDebugUnitTest` and `:app:testPlayDebugUnitTest`; phone acceptance remains separate.

## Foreground-service declaration for Play submission

RadioService declares `mediaPlayback|connectedDevice` and both matching foreground
permissions. USB acquisition requests both types; local file/network playback requests
mediaPlayback only. USB permission must be granted before starting acquisition.
In Play Console → App content → Foreground service permissions, declare media playback
for receiver/file audio and connected device for continuous user-started USB SDR IQ
acquisition/decoding, including silent data decoding. Supply the requested demonstration
showing explicit Start, USB permission, background decode/notification and explicit Stop.
Do not describe it as boot-started work: no receiver starts from BOOT_COMPLETED.
The Console declaration is an external publication step, not changed by the source build.
