#!/usr/bin/env bash
# Independent synthetic MPX encoder -> CU8 FM modulator -> actual native WFM
# channelizer/discriminator -> RDS pipeline. No off-air reception is claimed.
set -euo pipefail
cd "$(dirname "$0")/../.."
TEMPDIR="$(mktemp -d)"
trap 'rm -rf "$TEMPDIR"' EXIT
FIXTURE='core/src/test/resources/decoders/rds/mpx_weak_stereo.wav'
g++ -std=c++17 -O2 -Wall -Wextra -I. tools/rds/native_iq_to_mpx.cpp -o "$TEMPDIR/iq-to-mpx"
kotlinc core/src/main/kotlin/dev/carpathian/sdr/core/decoders/PcmWork.kt core/src/main/kotlin/dev/carpathian/sdr/core/decoders/rds/*.kt tools/rds/NativeRdsMpxCheck.kt -include-runtime -d "$TEMPDIR/rds.jar"
for rate in 1024000 2048000; do
  python3 tools/rds/modulate_mpx_iq.py "$FIXTURE" "$TEMPDIR/fm_${rate}.cu8" "$rate"
  "$TEMPDIR/iq-to-mpx" "$TEMPDIR/fm_${rate}.cu8" "$TEMPDIR/mpx_${rate}.f32" "$rate"
  java -Xmx512m -jar "$TEMPDIR/rds.jar" "$TEMPDIR/mpx_${rate}.f32"
done
