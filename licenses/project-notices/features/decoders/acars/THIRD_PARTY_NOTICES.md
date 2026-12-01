# ACARS test-only third-party notices

The production Kotlin ACARS implementation is new Zare code using the existing
Kotlin/JVM runtime and packet API. No acarsdec/libacars runtime code, executable,
JNI library or desktop server is linked into the Android application.

## acarsdec independent oracle and sample recording

Project: https://github.com/f00b4r0/acarsdec

Commit: a417fa27abf8c38b1d31393f0c7e02c83ad901ec

Copyright (C) 2007–2022, 2025 Thierry Leconte; (C) 2024–2026 Thibaut VARENE,
and other contributors identified in individual source files.

The pinned README declares **GPLv2-only**; full license and original notices are
preserved in `tools/acars/vendor/acarsdec-a417fa27.zip`, including `LICENSE.md`.
Some C file headers use the historical GNU Library GPL v2 wording. Preserve those
notices; this handoff does not resolve or silently relicense upstream's history.
The complete pinned archive, its sample `test.wav`, and derived golden expectations
are distributed as test-only material under the upstream distribution terms.
The separately supplied oracle driver is test-only glue for that source build.

Keep `tools/acars/` and `core/src/test/resources/decoders/acars/` outside APK
runtime sources/assets. The complete corresponding upstream sources accompany
the redistributed fixture. No prebuilt oracle binary is supplied.

## Downloaded host test toolchain

`test-dependencies.json` records exact Maven paths and SHA-256 hashes. These jars
are fetched into an external cache, not redistributed in this handoff or the APK:

- Kotlin compiler/stdlib/script runtime/test 2.0.21; Kotlin reflect 1.6.10;
  kotlinx-coroutines-core-jvm 1.6.4: JetBrains, Apache-2.0.
- JetBrains annotations 13.0: Apache-2.0.
- JUnit 4.13.2: Eclipse Public License 1.0.
- Hamcrest Core 1.3: BSD-3-Clause.
- IntelliJ trove4j 1.0.20200330: upstream LGPL-2.1 distribution; compiler-only.
- Eclipse JDT ECJ 3.38.0: Eclipse Public License 2.0; full-core Java test compilation only.

Any future runtime adoption of upstream decoder code is a separate dependency and
licensing decision for integration. This handoff proposes none.
