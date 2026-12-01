# Balloon host fixtures

ssdv-upstream-d1ceda81.tar.gz is the complete unmodified SSDV git tree at
https://codeberg.org/fsphil/ssdv commit d1ceda81b69f88741396f3e052b50c8ae40efb76.
Copyright and GPL/LGPL notices remain in that archive and native/ssdv/NOTICE.md.
Only the external host test executable uses main.c. No subprocess is used by Android.

The generated color card and its image content are dedicated to the public domain
under CC0-1.0. They contain no third-party media or private RF recordings. Test
source is GPL-3.0-or-later. Python Pillow is host-only and is not bundled in Android.
run_tests.py reconstructs the fixtures without a network request. The reference
SSDV encoder, not the new assembler, produces both packet streams. Corruption and
loss edits are host tests, not a new reference radio/modem encoder.

Wenet oracle: complete unmodified projecthorus/wenet tree at
bb97d2c0adc8ad3af5dc53babb4b9408ac3c1ce3, in wenet-upstream-bb97d2c0.tar.gz.
See native/wenet/NOTICE.md for mixed GPL/LGPL/BSD attribution. The host runner
extracts actual PacketTX.frame_packet and RFM98W_I2S.scramble methods without
importing hardware/serial/network modules; uses upstream tx/ldpc_enc.c and
src/fsk.c for the independent encoder/modulator; and compares src/fsk.c plus
unmodified drs232_ldpc/wenet_ldpc output on identical converted complex samples.
The test-only main driver is original GPL-3.0-or-later source. Generated IQ and
cards are synthetic CC0-1.0 data. Upstream pictures remain inside the oracle source
archive under upstream terms; they are neither generated fixtures nor APK assets.
