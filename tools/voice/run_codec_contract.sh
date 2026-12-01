#!/usr/bin/env bash
set -eu
root=$(cd "$(dirname "$0")/../.." && pwd)
out=$(mkdir -p "$1" && cd "$1" && pwd)
: "${JAVA_HOME:?Set JAVA_HOME to JDK 17}"
cd "$root"
for name in mbelib ecc ambe3600x2450 ambe3600x2400 imbe7200x4400; do
    cc -O2 -ffp-contract=off -fPIC -c "native/vendor/mbelib/$name.c" -o "$out/$name.o"
done
c++ -std=c++17 -O2 -ffp-contract=off -fPIC -shared \
    -I"$JAVA_HOME/include" -I"$JAVA_HOME/include/linux" -Inative -Inative/vendor/mbelib \
    voice-plugin/src/main/cpp/voice_jni.cpp native/dmr/codec/dmr_codec.cpp native/ysf/codec.cpp native/dstar/codec.cpp \
    "$out"/{mbelib,ecc,ambe3600x2450,ambe3600x2400,imbe7200x4400}.o -o "$out/libzare_voice.so"
"$JAVA_HOME/bin/javac" -d "$out" tools/voice/CodecContractCheck.java
"$JAVA_HOME/bin/java" -Djava.library.path="$out" -cp "$out" dev.carpathian.sdr.voice.CodecContractCheck
