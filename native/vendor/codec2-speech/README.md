# Codec 2 speech subset

Source is Codec 2 1.2.0, revision 06d4c11e699b0351765f10398abb4f663a984f36 of https://github.com/drowe67/codec2. The files in src/, codebook/ and generate_codebook.c come from upstream src/. COPYING and the per-file notices are retained. Generated config.h and codec2/version.h come from the upstream CMake configuration. The generated table source, upstream text codebooks and generator are all included. Run `bash native/vendor/codec2-speech/regenerate.sh` from the project root to recreate the six tables with a native C compiler.

The local change in src/sine.c makes the existing excitation PRNG seed thread-local and exposes a private seed-exchange function. Each receiver handle saves its own seed across calls. The recurrence and initial seed match upstream. This prevents a new call or simultaneous receiver from inheriting excitation state. No upstream modem, FreeDV, command line programs, fixed-point OpenDMR code or speech encoder is exposed by Zare.

The local changes in src/codec2.c and src/nlp.c release partially allocated decoder state and return an error if speech initialization runs out of memory.

## Rebuild or replace the shared speech library

Run from the project root. Configure JAVA_HOME for a host JNI build. For Android, use the same API and NDK as build 225.

```sh
cmake -S native/m17 -B /tmp/zare-m17-speech -G Ninja -DCMAKE_BUILD_TYPE=Release
cmake --build /tmp/zare-m17-speech
for abi in arm64-v8a x86_64; do
    cmake -S native/m17 -B "/tmp/zare-m17-$abi" -G Ninja -DCMAKE_BUILD_TYPE=Release \
      -DCMAKE_TOOLCHAIN_FILE="$ANDROID_HOME/ndk/28.2.13676358/build/cmake/android.toolchain.cmake" \
      -DANDROID_ABI="$abi" -DANDROID_PLATFORM=android-26
    cmake --build "/tmp/zare-m17-$abi" --target sdr_m17_speech
done
```

To build Zare against modified sources, replace the vendored sources or target in native/m17/CMakeLists.txt and rebuild the app using BUILDING.md. Keep the existing JNI class and open/decode/close entry points. The dedicated library has SONAME libsdr_m17_speech.so. Its three C entry points are also exported for testing and independent replacement. A 40 ms M17 frame produces 320 signed 16-bit mono samples at 8 kHz in either mode.

Codec 2 and the new speech wrappers carry LGPL-2.1 terms. KISS FFT carries its original three-clause BSD notice. Copies are under licenses/ and app/src/main/assets/licenses/. The RF decoder and the app use the project's license. For corresponding source distribution use this directory together with native/m17 and the app build files.

The same shared library contains the replaceable M17 stream decryption glue in `native/m17/crypto/` and the existing tiny-AES-c block source in `native/vendor/tiny-aes/`. Preserve `M17CryptoNative.openPayload` and the three speech JNI entry points when relinking.
