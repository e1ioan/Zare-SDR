plugins { kotlin("jvm") }
kotlin { jvmToolchain(17) }
dependencies {
    implementation("com.google.code.gson:gson:2.13.1")
    implementation("org.orekit:orekit:13.1.2")
    testImplementation(kotlin("test-junit"))
}

// Decoder tests exercise the same normalized JNI scanner used by Android.
val adsbHostDirectory = layout.buildDirectory.dir("adsb-host")
val compileAdsbHost by tasks.registering(Exec::class) {
    val hostName = System.getProperty("os.name").lowercase()
    val jniPlatform = when {
        hostName.contains("mac") || hostName.contains("darwin") -> "darwin"
        hostName.contains("win") -> "win32"
        else -> "linux"
    }
    val jdk = javaToolchains.launcherFor { languageVersion.set(JavaLanguageVersion.of(17)) }
    val sourceRoot = rootProject.layout.projectDirectory.dir("app/src/main/cpp")
    val library = adsbHostDirectory.map { it.file(System.mapLibraryName("sdr_adsb")) }
    inputs.files(sourceRoot.file("adsb_frontend.cpp"), sourceRoot.file("consumers/adsb_magnitude.h"),
        sourceRoot.file("pool/iq_convert.h"), sourceRoot.file("pool/iq_types.h"))
    inputs.files(rootProject.fileTree("native/common") { include("*.h", "*.def") })
    outputs.file(library)
    doFirst {
        val javaHome = jdk.get().metadata.installationPath.asFile
        adsbHostDirectory.get().asFile.mkdirs()
        commandLine(System.getenv("CXX") ?: if (jniPlatform == "darwin") "clang++" else "g++",
            "-std=c++17", "-O3", "-ffp-contract=off",
            if (jniPlatform == "darwin") "-dynamiclib" else "-shared", "-fPIC",
            "-I${javaHome}/include", "-I${javaHome}/include/$jniPlatform",
            sourceRoot.file("adsb_frontend.cpp").asFile, "-o", library.get().asFile)
    }
}
val compileAisHost by tasks.registering(Exec::class) {
    val hostName = System.getProperty("os.name").lowercase()
    val platform = if (hostName.contains("mac") || hostName.contains("darwin")) "darwin"
        else if (hostName.contains("win")) "win32" else "linux"
    val jdk = javaToolchains.launcherFor { languageVersion.set(JavaLanguageVersion.of(17)) }
    val sourceRoot = rootProject.layout.projectDirectory.dir("app/src/main/cpp")
    val library = adsbHostDirectory.map { it.file(System.mapLibraryName("sdr_ais")) }
    inputs.files(sourceRoot.asFileTree.matching { include("ais_frontend.cpp", "consumers/ais*.h", "pool/iq_*.h") })
    inputs.files(rootProject.fileTree("native/common") { include("*.h", "*.def") })
    outputs.file(library)
    doFirst {
        val home = jdk.get().metadata.installationPath.asFile
        adsbHostDirectory.get().asFile.mkdirs()
        commandLine(System.getenv("CXX") ?: if (platform == "darwin") "clang++" else "g++",
            "-std=c++17", "-O3", "-ffp-contract=off",
            if (platform == "darwin") "-dynamiclib" else "-shared", "-fPIC",
            "-I${home}/include", "-I${home}/include/$platform",
            sourceRoot.file("ais_frontend.cpp").asFile, "-o", library.get().asFile)
    }
}
tasks.withType<Test>().configureEach {
    dependsOn(compileAdsbHost, compileAisHost)
    systemProperty("java.library.path", adsbHostDirectory.get().asFile.absolutePath)
}


val checkDecoderRateLiterals by tasks.registering(Exec::class) {
    workingDir(rootProject.projectDir)
    commandLine("python3", "tools/rate_matrix/check_rate_literals.py")
}
tasks.named("compileKotlin") { dependsOn(checkDecoderRateLiterals) }
