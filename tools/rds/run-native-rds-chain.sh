#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/../.."
TEMP="$(mktemp -d)"
trap 'rm -rf "$TEMP"' EXIT
FIXTURE='core/src/test/resources/decoders/rds/mpx_256000_snr30_ppm0_offset0.wav'
g++ -std=c++17 -O2 -Wall -Wextra -I. tools/rds/native_iq_to_mpx.cpp -o "$TEMP/iq-to-mpx"
kotlinc core/src/main/kotlin/dev/carpathian/sdr/core/decoders/PcmWork.kt core/src/main/kotlin/dev/carpathian/sdr/core/decoders/rds/*.kt tools/rds/NativeRdsMpxCheck.kt -include-runtime -d "$TEMP/rds.jar"
for rate in 1024000 2048000; do
  python3 tools/rds/modulate_mpx_iq.py "$FIXTURE" "$TEMP/fm_${rate}.cu8" "$rate"
  "$TEMP/iq-to-mpx" "$TEMP/fm_${rate}.cu8" "$TEMP/mpx_${rate}.f32" "$rate"
  java -Xmx512m -jar "$TEMP/rds.jar" "$TEMP/mpx_${rate}.f32"
done
