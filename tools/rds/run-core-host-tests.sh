#!/usr/bin/env bash
# Full core JUnit4 suite without configuring the Android Gradle root project.
# Requires Kotlin 2.1.20, Java17, JUnit4.13.2 + Hamcrest1.3 jars.
# Set ECJ_JAR only on a JRE-only host; otherwise javac is used.
set -euo pipefail
cd "$(dirname "$0")/../.."
: "${JUNIT_JAR:?Path to junit-4.13.2.jar}"
: "${HAMCREST_JAR:?Path to hamcrest-core-1.3.jar}"
kotlin_root="$(dirname "$(dirname "$(command -v kotlinc)")")"
temp="$(mktemp -d)"
trap 'rm -rf "$temp"' EXIT
mkdir "$temp/java" "$temp/classes"
mapfile -t sources < <(find core/src/main/java -name '*.java' -type f)
if [[ -n "${ECJ_JAR:-}" ]]; then
  java -jar "$ECJ_JAR" -17 -nowarn -d "$temp/java" "${sources[@]}"
else
  javac --release 17 -d "$temp/java" "${sources[@]}"
fi
cp="$temp/java:$kotlin_root/lib/kotlin-test.jar:$kotlin_root/lib/kotlin-test-junit.jar:$JUNIT_JAR:$HAMCREST_JAR"
kotlinc core/src/main/kotlin core/src/test/kotlin -cp "$cp" -d "$temp/classes"
cat > "$temp/Run.kt" <<'KOTLIN'
import java.io.File
import org.junit.Test
import org.junit.runner.JUnitCore
fun main(args: Array<String>) {
    val dir=File(args[0])
    val classes=dir.walkTopDown().filter { it.extension=="class" && '$' !in it.name }
        .map { Class.forName(it.relativeTo(dir).path.removeSuffix(".class").replace('/', '.')) }
        .filter { c -> c.methods.any { it.isAnnotationPresent(Test::class.java) } }
        .sortedBy { it.name }.toList()
    println("Discovered ${classes.size} core test classes")
    val result=JUnitCore.runClasses(*classes.toTypedArray())
    result.failures.forEach { println(it.trace) }
    println("Tests=${result.runCount}, failures=${result.failureCount}, ignored=${result.ignoreCount}, timeMs=${result.runTime}")
    check(result.wasSuccessful())
}
KOTLIN
kotlinc "$temp/Run.kt" -cp "$cp" -d "$temp/runner"
java -Xmx1024m -cp "$temp/runner:$temp/classes:$cp:$kotlin_root/lib/kotlin-stdlib.jar:core/src/test/resources" RunKt "$temp/classes"
