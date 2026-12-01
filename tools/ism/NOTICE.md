# ISM sensor reference provenance

Runtime: original Kotlin envelope/pulse engine, protocol parsers, worker, state
and versioned IQ adapter. Field layouts and wire constants were reviewed against
the pinned upstream sources; this is not a clean-room specification claim.
No upstream rtl_433 runtime code is copied/linked and no native/Gradle dependency
or project-wide license change is introduced.

Test-only rtl_433: https://github.com/merbanan/rtl_433 at commit
f35183aaf1d2d905d422fd70bcae4eb7349d6186. Complete source archive is included in
vendor/rtl_433-f35183a.tar.gz; COPYING is reproduced in RTL433-GPL2.txt. Device
sources declare GPL-2.0-or-later. Preserve their notices; none belongs in APK.
The external executable is compiled locally only as an offline test oracle.

Auriol/Vauno recovery: factual field layout, timing and public examples in
src/devices/auriol_ahfl.c (Benjamin Larsson) and src/devices/vauno_en8822c.c
(Jamie Barron) at that same pin. IsmRecoveryTest uses their 42-bit examples
cross-checked by rtl_433 -R 183/-R 230 -y. The shared Kotlin parser and native
DC estimator are project code; no upstream decoder is linked into the app.
The user-provided RSP1B recording is used locally only; no private RF sample
or derived sample file is included in the source handoff.

Weather expansion: original Kotlin field and pulse parsers based on the factual
layouts in the same pin's prologue.c, tfa_twin_plus_30.3049.c, auriol_hg02832.c,
auriol_afw2a1.c, auriol_aft77b2.c, gt_wt_02.c, gt_wt_03.c, lacrosse_tx141x.c,
acurite.c, oregon_scientific.c, fineoffset_wh1080.c and fineoffset_wh1050.c.
The original upstream authors and license headers remain in the complete
test-only oracle archive. Selected expanded recordings are from rtl_433_tests
at 1bd5af52f389f0150bda566437e7d5e17e11fc7f; exact upstream paths, file hashes,
nominal/declared centers and negative-control descriptions are in
weather-expansion-fixtures.json. The TX141TH synthetic case uses the published
codes_test.txt row from that commit. Independently checked generated 986 and
Oregon rain vectors are distinct from recorded RF evidence. No recording or
resampled derivative is part of the handoff/APK.

Original sensor captures and factual expected measurement JSON:
https://github.com/merbanan/rtl_433_tests at commit
1aa8c29d6b9383739d1aeed495dbc5069b704392. Exact selected paths are in
vendor/captures/SOURCES.json. These small interoperability recordings/measurement
vectors are test data with original attribution; no new license grant is
asserted for that repository. No pictures, manuals or proprietary SDKs are used.
They are archived recordings, not signals received by this user or phone.

Converted CU8 uses SciPy rational resampling from original 250 kHz to actual
1.024/2.048 MHz; samples are never relabelled. The same independent oracle checks
both original and converted data. Original generic gfile names do not establish
precise hardware center; declared nominal test center is not a measured carrier
frequency. Filename/readme metadata is retained where available.

Protocol vectors are bit-level sensor wire data, with expected fields checked
by the independent decoder. Native PWM inversion conventions differ from the
Kotlin physical-long-pulse convention and are explicitly handled in reproduce.
WH5/TFA supplemental vectors are locally assembled and externally validated;
that is distinct from the real captured RF evidence. No claim of universal
sensor support or cryptographic/authenticated integrity.

NumPy 2.3.5 / SciPy 1.17.0 and compiler/JUnit JARs are external test dependencies,
not Android/runtime assets. Fixture/source SHA-256 and pins are recorded in
PROVENANCE.json. Do not ship test captures/oracle source inside the application.

FSK increment: independently implemented frequency discriminator, run timing,
CRC validation and selected weather parsers reviewed against the factual wire layouts
in the same pinned oracle's bresser_5in1.c, bresser_6in1.c and fineoffset.c.
The previous m_bus.c reference is retained only for negative-control tests;
Wireless M-Bus is intentionally not decoded by Zare. The thirteen recorded fixtures and exact hashes are in
fsk-expansion-fixtures.json. Test-only oracle checks use original recorded
samples before true rational resampling to Zare's qualified rates. The user's
own 868 MHz recording stays local and is represented only by aggregate counts.
