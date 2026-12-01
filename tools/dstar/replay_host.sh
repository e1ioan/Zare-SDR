#!/usr/bin/env bash
# JDK 17, Kotlin 2.1.20, android.jar and the built core classes plus Gson.
set -eu
root=$(cd "$(dirname "$0")/../.." && pwd)
out=$(mkdir -p "$1" && cd "$1" && pwd)
: "${JAVA_HOME:?}" "${KOTLIN_HOME:?}" "${ANDROID_HOME:?}" "${CORE_CP:?}"
cd "$root"
t=tools/dstar
app=app/src/main/java/dev/carpathian/sdr
cpp=app/src/main/cpp
flags=(-O2 -fPIC -ffp-contract=off -std=c++17 -I"$JAVA_HOME/include" -I"$JAVA_HOME/include/linux")
c++ -std=c++17 -O2 "$t/modem_test.cpp" -pthread -o "$out/modem"
"$out/modem" "$t/mmdvm.bin" checks "$t/mmdvm-bad.bin" "$out"
bash tools/voice/run_codec_contract.sh "$out"
c++ "${flags[@]}" -shared -pthread "$cpp"/{wp1_jni,pool_output_wait_jni,dstar_pool_route_jni,pool/iq_pool,consumers/am_consumer,consumers/vfo_consumer,consumers/spectrum_consumer}.cpp native/common/ambe_half_rate.cpp tools/m17/audio_sink.cpp -o "$out/libsdr_dsp.so"
c++ "${flags[@]}" -shared native/dstar/{codec,codec_jni}.cpp "$out"/{mbelib,ecc,ambe3600x2400}.o -o "$out/libsdr_dmr.so"
cp="$CORE_CP:$ANDROID_HOME/platforms/android-36/android.jar:$KOTLIN_HOME/lib/kotlinx-coroutines-core-jvm.jar:$out"
"$KOTLIN_HOME/bin/kotlinc" -jvm-target 17 -cp "$cp" "$app"/{NativeAudio,PoolRoute,Wp1Stream,M17Runtime,M17SessionKey,DstarRuntime,DstarReader,DstarSpeech,ReceivedTargetRepository}.kt "$t"/{ReplayProvider,ReplayCheck}.kt -d "$out/replay.jar"
for v in full api2 v1 absent; do
    "$JAVA_HOME/bin/java" -Xcheck:jni -Djava.library.path="$out" -cp "$out/replay.jar:$cp:$KOTLIN_HOME/lib/kotlin-stdlib.jar" dev.carpathian.sdr.ReplayCheck "$out" "$v"
done
