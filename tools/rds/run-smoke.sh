#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/../.."
KOTLIN_HOME="$(dirname "$(dirname "$(command -v kotlinc)")")"
TEST_JAR="$KOTLIN_HOME/lib/kotlin-test.jar"
TEMP_DIR="$(mktemp -d)"
trap 'rm -rf "$TEMP_DIR"' EXIT
sed '/import kotlin.test.Test/d; s/@Test fun /fun /g' core/src/test/kotlin/dev/carpathian/sdr/core/decoders/rds/RdsEngineTest.kt > "$TEMP_DIR/RdsEngineTest.kt"
cat > "$TEMP_DIR/Main.kt" <<'KT'
import dev.carpathian.sdr.core.decoders.rds.RdsEngineTest
fun main() {
  val test = RdsEngineTest()
  test.completePsAndRdsFlags()
  test.corruptedCheckwordMustNotPublish()
  test.chunksAndGaps()
  test.radiotextTwoAAndAbChange()
  test.rejectUnsupportedRate()
  test.twoBUsesCPrimeAndTwoByteText()
  test.mismatchedOffsetIsRejected()
  test.wrongSourceMetadataAndClose()
  test.changedPsSegmentDoesNotExposePreviousFragments()
  test.changedRtSegmentDoesNotExposePreviousMessageTail()
  test.malformedBitBlockIsRejectedWithoutConsumingItsPrefix()
  test.eofIsIdempotentUnlockedAndRequiresNewStart()
  println("PASS: 12 RDS protocol tests")
}
KT
kotlinc core/src/main/kotlin/dev/carpathian/sdr/core/decoders/PcmWork.kt core/src/main/kotlin/dev/carpathian/sdr/core/decoders/rds/*.kt "$TEMP_DIR"/*.kt -cp "$TEST_JAR" -include-runtime -d "$TEMP_DIR/test.jar"
java -cp "$TEMP_DIR/test.jar:$TEST_JAR" MainKt
