plugins {
    id("com.android.application")
    kotlin("android")
}

android {
    namespace = "dev.carpathian.sdr.voice"
    compileSdk = 36
    buildToolsVersion = "36.0.0"
    ndkVersion = "28.2.13676358"
    defaultConfig {
        applicationId = "dev.carpathian.sdr.voice"
        minSdk = 26
        targetSdk = 36
        versionCode = 277
        versionName = "1.3.3"
        // Public Play App Signing certificates for classical and hybrid signing.
        val playSigners = listOf(
            "0B3A0B55411C1802726136D801CA1897695D47EEFF1C021CB80F3F324BC8D119",
            "E059977D0F9D382133C1BC23075EC15207188238E4D916F1F888A4DCFC46F436",
        ).joinToString(",")
        val clients = providers.gradleProperty("zareVoiceClientCert").orElse(playSigners).get()
        require(clients.isEmpty() || clients.split(",").all { it.matches(Regex("[0-9a-fA-F]{64}")) })
        buildConfigField("String", "CLIENT_CERTS", "\"$clients\"")
        ndk { abiFilters += listOf("arm64-v8a", "x86_64") }
    }
    externalNativeBuild { cmake { path = file("src/main/cpp/CMakeLists.txt"); version = "3.22.1" } }
    sourceSets.getByName("main").aidl.srcDir(rootProject.file("voice-api/src/main/aidl"))
    sourceSets.getByName("main").assets.srcDir(rootProject.file("licenses"))
    buildFeatures { aidl = true; buildConfig = true }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    kotlinOptions { jvmTarget = "17" }
}
