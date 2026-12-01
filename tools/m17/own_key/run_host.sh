#!/usr/bin/env bash
# Run after :core:jar. KOTLIN_CP is a colon-separated Kotlin 2.1.20 compiler/stdlib classpath.
set -euo pipefail
root=$(cd "$(dirname "$0")/../../.." && pwd)
work=$(realpath "${1:?scratch directory}"); libm17=$(realpath "${2:?pinned libm17 checkout}"); dsd=$(realpath "${3:?pinned DSD-neo checkout}")
test "$(git -C "$libm17" rev-parse HEAD)" = 49c3010ab180108286178051be882947ecc14e74
cd "$root"
cmake -S tools/m17/own_key/host -B "$work/host" -G Ninja -DCMAKE_BUILD_TYPE=Release
cmake --build "$work/host" -j3
bash tools/m17/own_key/build_oracle.sh "$dsd" "$work/oracle.so"
make -C "$libm17" -j3
python3 tools/m17/own_key/vectors.py "$libm17/libm17.so" "$work/oracle.so" "$work/host" "$work/matrix"
jar=$(ls core/build/libs/core*.jar | head -1)
app=app/src/main/java/dev/carpathian/sdr
"$JAVA_HOME/bin/java" -cp "$KOTLIN_CP" org.jetbrains.kotlin.cli.jvm.K2JVMCompiler -no-stdlib -no-reflect -jvm-target 17 -classpath "$KOTLIN_CP:$jar" -d "$work/check.jar" "$app/M17Speech.kt" "$app/M17SessionKey.kt" tools/m17/own_key/{Check,Edges}.kt
"$JAVA_HOME/bin/java" -Djava.library.path="$work/host/speech" -cp "$work/check.jar:$jar:$KOTLIN_CP" dev.carpathian.sdr.CheckKt "$work/matrix"
