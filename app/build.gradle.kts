plugins {
    id("com.android.application")
    kotlin("android")
    id("org.jetbrains.kotlin.plugin.compose")
    id("com.google.devtools.ksp")
}
android {
    namespace = "dev.carpathian.sdr"
    compileSdk = 36
    buildToolsVersion = "36.0.0"
    ndkVersion = "28.2.13676358"
    defaultConfig {
        applicationId = "dev.carpathian.sdr"
        minSdk = 26
        targetSdk = 36
        testInstrumentationRunner = "dev.carpathian.sdr.DmrInstrumentation"
        versionCode = 277
        versionName = "1.3.3"
        // Field builds exercise additional RF centers until each board has a recorded RF run.
        val wideFieldTest = providers.gradleProperty("zareRspWideFieldTest")
            .map { it.toBooleanStrict() }.getOrElse(false)
        buildConfigField("boolean", "RSP_WIDE_FIELD_TEST", wideFieldTest.toString())
        ndk { abiFilters += listOf("arm64-v8a", "x86_64") }
        externalNativeBuild { cmake { cppFlags += "-std=c++17" } }
    }
    flavorDimensions += "distribution"
    productFlavors {
        create("full") {
            dimension = "distribution"
            applicationIdSuffix = ".full"
            manifestPlaceholders["zareLabel"] = "Zare Full"
            buildConfigField("boolean", "DMR_VOICE_ENABLED", "true")
            externalNativeBuild { cmake { arguments += "-DZARE_DMR_VOICE=ON" } }
        }
        create("play") {
            dimension = "distribution"
            manifestPlaceholders["zareLabel"] = "Zare"
            buildConfigField("boolean", "DMR_VOICE_ENABLED", "false")
            val cert = providers.gradleProperty("zareVoicePluginCert")
                .orElse("53DD634CA38C8CC56A84F19AB1229246A4A181829F1E27070D7598108C27CD40")
                .get()
            require(cert.isEmpty() || cert.matches(Regex("[0-9a-fA-F]{64}")))
            buildConfigField("String", "VOICE_PLUGIN_CERT", "\"$cert\"")
            externalNativeBuild { cmake { arguments += "-DZARE_DMR_VOICE=OFF" } }
        }
    }
    productFlavors.getByName("full").buildConfigField("String", "VOICE_PLUGIN_CERT", "\"\"")
    sourceSets.getByName("main").aidl.srcDir(rootProject.file("voice-api/src/main/aidl"))
    externalNativeBuild { cmake { path = file("src/main/cpp/CMakeLists.txt"); version = "3.22.1" } }
    buildTypes.getByName("debug") {
        externalNativeBuild { cmake { arguments += "-DZARE_RSP_PROBE=ON" } }
    }
    buildTypes.getByName("release") {
        // Keep the already-supported RSP receiver available in the publishing variant too.
        externalNativeBuild { cmake { arguments += "-DZARE_RSP_PROBE=ON" } }
    }
    val productionStore = providers.environmentVariable("ZARE_RELEASE_STORE_FILE").orNull
    if (productionStore != null) {
        val productionSigning = signingConfigs.create("production") {
            storeFile = file(productionStore)
            storePassword = providers.environmentVariable("ZARE_RELEASE_STORE_PASSWORD").orNull
                ?: error("ZARE_RELEASE_STORE_PASSWORD is required with ZARE_RELEASE_STORE_FILE")
            keyAlias = providers.environmentVariable("ZARE_RELEASE_KEY_ALIAS").orNull
                ?: error("ZARE_RELEASE_KEY_ALIAS is required with ZARE_RELEASE_STORE_FILE")
            keyPassword = providers.environmentVariable("ZARE_RELEASE_KEY_PASSWORD").orNull
                ?: error("ZARE_RELEASE_KEY_PASSWORD is required with ZARE_RELEASE_STORE_FILE")
        }
        productFlavors.getByName("play").signingConfig = productionSigning
    }
    // Both distributed debug APKs and release builds use R8. This switch exists for
    // reproducible same-source size comparisons and local debugging only.
    buildTypes.configureEach {
        val shrink = providers.gradleProperty("zareMinify").map(String::toBoolean).getOrElse(true)
        isMinifyEnabled = shrink
        isShrinkResources = shrink
        proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
    }
    signingConfigs.getByName("debug") {
        val savedKey=rootProject.file("signing/debug.keystore")
        if(savedKey.exists()) {
            storeFile=savedKey
            storePassword="android"
            keyAlias="androiddebugkey"
            keyPassword="android"
        }
    }
    packaging.resources.excludes += "META-INF/services/com.sun.source.util.Plugin"
    sourceSets.getByName("test").resources.srcDir("schemas")
    testOptions {unitTests.isIncludeAndroidResources = true}
    buildFeatures { compose = true; buildConfig = true; aidl = true }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    kotlinOptions { jvmTarget = "17" }
}
dependencies {
    testImplementation("org.robolectric:robolectric:4.14.1")
    testImplementation("junit:junit:4.13.2")
    testImplementation("androidx.compose.ui:ui-test-junit4")
    implementation("androidx.room:room-runtime:2.7.2")
    implementation("androidx.room:room-ktx:2.7.2")
    ksp("androidx.room:room-compiler:2.7.2")
    implementation(project(":core"))
    implementation("org.maplibre.gl:android-sdk-opengl:13.7.1")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation(platform("androidx.compose:compose-bom:2025.05.01"))
    implementation("androidx.activity:activity-compose:1.10.1")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.9.0")
}
ksp {arg("room.schemaLocation", "$projectDir/schemas")}
