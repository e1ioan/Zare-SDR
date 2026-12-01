#!/usr/bin/env bash
set -euo pipefail
root=$(cd "$(dirname "$0")/../../.." && pwd)
work=$(realpath "$1"); files=$(realpath "$2"); mode=${3:-correct}
cd "$root"
p=app/src/main/cpp
app=app/src/main/java/dev/carpathian/sdr
if [[ "$mode" == build ]]; then
  g++ -O3 -std=c++17 -shared -pthread -fPIC -I"$JAVA_HOME/include" -I"$JAVA_HOME/include/linux" \
    "$p"/{wp1_jni,pool_output_wait_jni,m17_pool_route_jni}.cpp "$p/pool/iq_pool.cpp" \
    "$p"/consumers/{am_consumer,vfo_consumer,spectrum_consumer,m17_pool_consumer}.cpp \
    native/m17/{frame,modem}.cpp tools/m17/audio_sink.cpp -o "$work/host/libsdr_dsp.so"
fi
cp="$KOTLIN_CP:$ANDROID_HOME/platforms/android-36/android.jar:core/build/libs/core.jar"
if [[ "$mode" == build ]]; then
  "$JAVA_HOME/bin/java" -cp "$cp" org.jetbrains.kotlin.cli.jvm.K2JVMCompiler -no-stdlib -no-reflect -jvm-target 17 -classpath "$cp" -d "$work/phone.jar" \
    "$app"/{NativeAudio,PoolRoute,Wp1Stream,M17Runtime,M17Speech,M17SessionKey,M17Reader,ReceivedTargetRepository}.kt tools/m17/own_key/PhoneCheck.kt
else
  "$JAVA_HOME/bin/java" -Djava.library.path="$work/host:$work/host/speech" -cp "$work/phone.jar:$cp" dev.carpathian.sdr.ReplayCheck "$files" "$mode"
fi
