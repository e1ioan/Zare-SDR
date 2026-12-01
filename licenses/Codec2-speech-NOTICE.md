# Codec 2 speech for M17

Codec 2 1.2.0 by David Rowe and contributors is built in libsdr_m17_speech.so. The corresponding source, generated tables, original per-file copyright and license headers, and local PRNG isolation change are under native/vendor/codec2-speech. The library build and JNI wrapper are under native/m17. See the project THIRD_PARTY.md for the exact revision and rebuild instructions. The distributed license is in Codec2-speech-LGPL-2.1.txt. The embedded KISS FFT code is by Mark Borgerding and carries the terms in Codec2-speech-KISS-FFT.txt.

The M17 own-key stream and JNI glue in native/m17/crypto is distributed under LGPL-2.1-or-later. AES uses the Unlicense block implementation from kokke/tiny-AES-c, commit 23856752fbd139da0b8ca6e471a13d5bcc99a08d, included in native/vendor/tiny-aes.
