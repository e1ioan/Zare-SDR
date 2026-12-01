plugins {
    id("com.android.application") version "8.10.1" apply false
    kotlin("android") version "2.1.20" apply false
    kotlin("jvm") version "2.1.20" apply false
    id("org.jetbrains.kotlin.plugin.compose") version "2.1.20" apply false
    id("com.google.devtools.ksp") version "2.1.20-1.0.32" apply false
}

// Build-only formatter; excluded from APK/runtime dependencies.
val ktfmtTool by configurations.creating
 dependencies { ktfmtTool("com.facebook:ktfmt:0.55:with-dependencies@jar") { isTransitive = false } }
val formattedSources = files(
    fileTree("app/src") { include("**/*.kt"); exclude("**/*Reference*.kt", "**/DecoderHostTest.kt") },
    fileTree("core/src") { include("**/*.kt"); exclude("**/*Reference*.kt", "**/DecoderHostTest.kt") },
    fileTree("voice-plugin/src") { include("**/*.kt") },
)
fun registerKotlinFormatTask(name: String, verify: Boolean) = tasks.register<JavaExec>(name) {
    group = "verification"
    description = if (verify) "Check Kotlin formatting with pinned ktfmt 0.55" else "Format maintained Kotlin sources with ktfmt 0.55"
    classpath = ktfmtTool
    mainClass.set("com.facebook.ktfmt.cli.Main")
    args("--kotlinlang-style", "--do-not-remove-unused-imports")
    if (verify) args("--dry-run", "--set-exit-if-changed")
    args(formattedSources.files.sorted().map { it.absolutePath })
}
registerKotlinFormatTask("formatKotlin", false)
registerKotlinFormatTask("checkKotlinFormat", true)
