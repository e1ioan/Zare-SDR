#!/usr/bin/env bash
# Standalone Kotlin host fallback when the project's Gradle/Android SDK is unavailable.
# Authoritative validation remains ./gradlew :core:test :app:testDebugUnitTest.
set -euo pipefail
cd "$(dirname "$0")/../.."
KOTLIN_HOME="$(dirname "$(dirname "$(command -v kotlinc)")")"
TEST_JAR="$KOTLIN_HOME/lib/kotlin-test.jar"
TEMP="$(mktemp -d)"
trap 'rm -rf "$TEMP"' EXIT
for file in \
  core/src/test/kotlin/dev/carpathian/sdr/core/decoders/rds/RdsEngineTest.kt \
  core/src/test/kotlin/dev/carpathian/sdr/core/decoders/rds/RdsPipelineTest.kt \
  core/src/test/kotlin/dev/carpathian/sdr/core/decoders/rds/RdsIndependentTest.kt \
  core/src/test/kotlin/RdsMpxReviewTest.kt; do
    sed -E '/^[[:space:]]*import kotlin\.test\.Test[[:space:]]*$/d; s/@Test([[:space:]]+|$)//g' "$file" > "$TEMP/$(basename "$file")"
done
cat > "$TEMP/Run.kt" <<'KOTLIN'
import dev.carpathian.sdr.core.decoders.rds.*
fun main() {
  val p=RdsEngineTest()
  p.completePsAndRdsFlags();p.corruptedCheckwordMustNotPublish();p.chunksAndGaps()
  p.radiotextTwoAAndAbChange();p.rejectUnsupportedRate();p.twoBUsesCPrimeAndTwoByteText()
  p.mismatchedOffsetIsRejected();p.wrongSourceMetadataAndClose()
  p.changedPsSegmentDoesNotExposePreviousFragments();p.changedRtSegmentDoesNotExposePreviousMessageTail()
  p.malformedBitBlockIsRejectedWithoutConsumingItsPrefix();p.eofIsIdempotentUnlockedAndRequiresNewStart()
  p.bVersionMustRepeatPiInCPrime();p.invalidGroupAfterLockPublishesLossAndStaleStation()
  p.groupCountContinuesUpdatingAfterLock()
  println("PASS 15 RDS protocol tests")
  val r=RdsMpxReviewTest()
  r.suppliedSmokeRunsAgainstReviewed0241ProtocolClasses();r.chunkSizesPreserveBitsAndSourceSampleTimestamps()
  r.updatedProtocolEofRemainsIdempotentAndRejectsMoreInput();r.rejectedFirstBlockMustNotBindSourceClock()
  r.newSourceStartMustNotCarryPreviousSourceTimestamp();r.unmarkedMissingInitialSamplesMustBeRejected()
  r.sustainedSymbolClockOffsetRequiresTimingRecovery()
  println("PASS 7 previous frontend review tests")
  val m=RdsPipelineTest()
  m.narrowbandFIRRejectsHighStereoSideband();m.weakRdsWithStrongStereoAndNoiseDecodes()
  m.mpxFixtureDecodesAllFields();m.outputAndClockAreIndependentOfBlockBoundaries()
  m.streamingFIRRejectsAliasing114kOnto57k();m.charsetUsesRdsNotLatin1()
  m.lossOfGroupsExpiresStationAndDoesNotGenerateFalseNewText()
  m.unsupportedRateAndMalformedBlockDoNotBindClock()
  m.noSignalAndNoiseAfterStationExpireWithoutInventedText()
  m.retuneDuringSlowObserverCannotMakeOldEpochCurrent()
  m.workerQueueOverflowInvalidatesEpochAndNeverRejoins()
  m.firstSourceBlockMustMatchDeclaredOriginEvenAfterEmptyInput();m.extendedCharactersMatchPublishedEncoderTable()
  println("PASS 13 pipeline tests")
  val independent=RdsIndependentTest()
  independent.upstreamEncoderAGroupVectors();independent.upstreamCrcBGroupVectors()
  independent.singleBitErrorsAreRejectedAndCleanGroupsReacquire()
  independent.swappedLegacyOffsetsAreNotAccepted();independent.lockedBoundaryIgnoresOverlappingA()
  independent.truncatedAndMisorderedGroupsAreRejected()
  independent.independentShapedMpxAt171k();independent.independentShapedMpxAt256k()
  independent.independentWeakNoisyClockOffsetMpx();independent.independentChunksAndNonzeroOrigin()
  println("PASS 10 independent encoder checks")
  println("PASS 45 RDS Kotlin host checks total")
}
KOTLIN
kotlinc core/src/main/kotlin/dev/carpathian/sdr/core/decoders/PcmWork.kt core/src/main/kotlin/dev/carpathian/sdr/core/decoders/rds/*.kt \
  "$TEMP"/*.kt -cp "$TEST_JAR" -include-runtime -d "$TEMP/rds-tests.jar"
java -Xmx512m -cp "$TEMP/rds-tests.jar:$TEST_JAR" RunKt
