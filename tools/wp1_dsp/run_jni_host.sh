#!/usr/bin/env bash
# Linux host integration test of the same JNI/DSP code shipped in the APK.
set -euo pipefail
root=$(cd "$(dirname "$0")/../.." && pwd)
jdk=${JAVA_HOME:-$(cat /tmp/jdk17/location.txt)}
src="$root/app/src/main/cpp"
build=$(mktemp -d)
trap 'rm -rf "$build"' EXIT
"${CXX:-g++}" -std=c++17 -O2 -shared -fPIC -pthread -Wall -Wextra -Werror \
    -I"$jdk/include" -I"$jdk/include/linux" \
    "$src/wp1_jni.cpp" "$src/pool/iq_pool.cpp" "$src/consumers/am_consumer.cpp" "$src/consumers/vfo_consumer.cpp" \
    "$src/consumers/spectrum_consumer.cpp" -o "$build/libzare_wp1_jni_test.so"
"$jdk/bin/javac" -d "$build" "$root/tools/wp1_dsp/Wp1Native.java"
"$jdk/bin/java" -Xcheck:jni -Djava.library.path="$build" -cp "$build" dev.carpathian.sdr.Wp1Native
