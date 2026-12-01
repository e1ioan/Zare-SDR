# RDS dependencies and fixture provenance — 0.24.7 repair

## Application runtime

No new runtime dependency or vendor implementation. The two runtime fixes are
in Zare's existing Kotlin RdsGroups.kt. No native ABI/JNI/build change, executable
process, network feed, permission, service, USB ownership or version change.

## Independent test-only encoder

PiFmRds, https://github.com/ChristopheJacquet/PiFmRds
Revision: 777f8e52648b88156483d067e24e0b8682abe8c1
Copyright (C) 2014 Christophe Jacquet, F8FTK and contributors.
License: GNU GPL version 3 or later; complete text in vendor/pifmrds/LICENSE.

The unmodified rds.c/rds.h, rds_strings.c/rds_strings.h,
waveforms.c/waveforms.h and generate_waveforms.py are in vendor/pifmrds.
VENDOR_SHA256.json records upstream paths, pin and byte hashes. The precomputed
waveforms are upstream's shaped RDS symbols; generation uses these exact tables,
not the unrelated Zare rectangular-pulse encoder. generate_waveforms.py is
included for table provenance; regenerating those tables requires upstream
Pydemod, but normal fixture regeneration does not.

pifmrds_fixture.c and generate_independent.py are GPL-3.0-or-later test drivers.
They compile this vendor source into a temporary offline fixture generator.
The C encoder is never linked into core/app, never packaged in an APK, never
executed by Android, and is not a radio transmitter in this harness: it only
writes files. All source needed to build this harness and its license is included.
Generated pifmrds WAV/bit fixtures are distributed with the same GPL-3.0-or-later
notice conservatively; their JSON records the exact source and signal settings.

A vectors and shaped MPX: original get_rds_group / get_rds_samples. B vectors:
upstream CRC routine plus explicit 0B/2B payloads and standard C'/D offsets;
upstream itself schedules only A groups. Boundary vector: upstream CRC with
three specified 2A payloads. Neither path calls Zare's encoder/checkword code.
The time() symbol is replaced at compile time with a fixed UTC timestamp so
upstream CT scheduling is deterministic. No vendor source file is edited.

## Supplemental Zare fixtures

generate_mpx_fixture.py and generate_stereo_stress.py remain local regression
encoders. Their former D/C' constants duplicated the decoder defect, so their
historical passes were NOT independent conformance evidence. They have been
corrected and all three original WAVs regenerated. Their expected station
values and impairment settings are unchanged. PiFmRds is now the external
encoder authority for the new tests; none of these fixtures is an off-air capture.

## redsea evaluation (not adopted or redistributed)

https://github.com/windytan/redsea
Inspected revision: 7555c9f6259d50718697ee8c9f218ea012c6892c (source version 1.3.1).
Primary files inspected: LICENSE, meson.build, src/constants.hh,
src/block_sync.cc, src/dsp/subcarrier.cc and ext/iconvpp/iconv.hpp.

constants.hh declares a 128000 Hz minimum MPX rate and 171000 Hz DSP target.
The direct polynomial offset values in block_sync.cc independently confirm
C'=0b1101010000 (0x350), D=0b0110110100 (0x1B4). Its matrix syndromes are a
DIFFERENT representation and must not be pasted into Zare's polynomial table.

redsea's root license is MIT; individual inspected DSP/block sources have ISC
permission notices, and iconvpp includes its BSD-3-Clause notice. Its desktop
build uses C++17, liquid-dsp, libsndfile, iconv, nlohmann-json, Meson/Ninja;
Catch2/Perl/SoX/git-lfs are test tooling. Those dependencies are not added here.
A future native adoption must pin/audit their actual selected revisions and
licenses separately, preserve each notice, and implement an in-process adapter
with Android ABI/lifetime tests. No claim that the desktop executable is an
Android library is made.

Decision: retain the existing Kotlin engine for this narrow repair. Independent
shaped/noisy MPX proves the two protocol fixes resolve the reproduced failures;
a native port would add unneeded build, lifecycle and license surface here.
No redsea source is distributed, so its licenses are referenced, not bundled
as though it were an adopted dependency.

## Host-only validation tools

Kotlin compiler 2.1.20 (Apache-2.0), JUnit 4.13.2 (EPL-1.0), Hamcrest 1.3
(BSD-3-Clause), Eclipse ECJ 3.37.0 (EPL-2.0), OpenJDK 17, GCC 13.3.0,
Python/NumPy/SciPy. These are external build/test tools, not bundled runtime
libraries. Exact observed versions and commands are in REPORT.md.
