#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/../.."
temp="$(mktemp -d)"
trap 'rm -rf "$temp"' EXIT
g++ -std=c++17 -O2 -Wall -Wextra -I. tools/rds/native_iq_to_mpx.cpp -o "$temp/iq-to-mpx"
kotlinc core/src/main/kotlin/dev/carpathian/sdr/core/decoders/PcmWork.kt core/src/main/kotlin/dev/carpathian/sdr/core/decoders/rds/*.kt tools/rds/NativeRdsMpxCheck.kt -include-runtime -d "$temp/rds.jar"
for rate in 1024000 2048000; do
  python3 tools/rds/modulate_mpx_iq.py core/src/test/resources/decoders/rds/pifmrds_256000_noisy.wav "$temp/fm.cu8" "$rate"
  "$temp/iq-to-mpx" "$temp/fm.cu8" "$temp/mpx.f32" "$rate"
  java -Xmx512m -jar "$temp/rds.jar" "$temp/mpx.f32" pifmrds
done
