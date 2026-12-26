import com.android.build.api.variant.FilterConfiguration

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

val defaultIpv4Only = providers.environmentVariable("XRAYKEEPER_ANDROID_DEFAULT_IPV4_ONLY").orNull == "true"
val appVersion = rootProject.file("../../APP_VERSION").readText().trim()
val coreCommit = rootProject.file("../../CORE_COMMIT").takeIf { it.isFile }?.readText()?.trim()
    ?.takeIf { it.matches(Regex("[0-9a-f]{40}")) } ?: ""
val appBuildNumber = providers.environmentVariable("XRAYKEEPER_ANDROID_VERSION_CODE").orNull?.takeIf { it.isNotEmpty() } ?: "20"
val appVersionCode = requireNotNull(appBuildNumber.toIntOrNull()?.takeIf { it in 1..2_100_000_000 }) {
    "XRAYKEEPER_ANDROID_VERSION_CODE must be a positive Android version code"
}
// Also build a smaller APK for each processor type. Each APK needs its own version code: the
// universal one has the code of the release, a multiple of 10, and the others follow it.
val splitApks = providers.environmentVariable("XRAYKEEPER_ANDROID_SPLIT_APKS").orNull == "true"
val abis = listOf("arm64-v8a", "x86_64")
require(!splitApks || appVersionCode % 10 == 0) {
    "XRAYKEEPER_ANDROID_VERSION_CODE must be a multiple of 10 to build an APK for each processor type"
}

android {
    namespace = "io.github.agentram.xraykeeper.tunnel"
    compileSdk {
        version = release(37) { minorApiLevel = 2 }
    }
    buildToolsVersion = "36.0.0"

    defaultConfig {
        applicationId = "io.github.agentram.xraykeeper.tunnel"
        minSdk = 29
        targetSdk = 36
        versionCode = appVersionCode
        versionName = appVersion
        buildConfigField("boolean", "DEFAULT_IPV4_ONLY", defaultIpv4Only.toString())
        buildConfigField("String", "CORE_COMMIT", "\"$coreCommit\"")
        if (!splitApks) ndk { abiFilters += abis }
    }

    splits.abi {
        isEnable = splitApks
        reset()
        include(*abis.toTypedArray())
        isUniversalApk = true
    }
    // The splits do not filter the universal APK. A library for another processor type would
    // let it install on a phone where the VPN engine is missing.
    packaging.jniLibs.excludes += listOf("lib/armeabi-v7a/**", "lib/x86/**")

    buildTypes.getByName("debug") {
        applicationIdSuffix = ".dev"
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    // CI and local development can build an unsigned release bundle. Upload
    // signing is enabled only when an external keystore is explicitly supplied.
    val uploadStore = providers.environmentVariable("XRAYKEEPER_ANDROID_KEYSTORE").orNull
    if (uploadStore != null) {
        signingConfigs.create("upload") {
            storeFile = file(uploadStore)
            storePassword = providers.environmentVariable("XRAYKEEPER_ANDROID_STORE_PASSWORD").get()
            keyAlias = providers.environmentVariable("XRAYKEEPER_ANDROID_KEY_ALIAS").get()
            keyPassword = providers.environmentVariable("XRAYKEEPER_ANDROID_KEY_PASSWORD").get()
        }
        buildTypes.getByName("release").signingConfig = signingConfigs.getByName("upload")
    }
}

androidComponents.onVariants { variant ->
    if (splitApks) variant.outputs.forEach { output ->
        val abi = output.filters.firstOrNull { it.filterType == FilterConfiguration.FilterType.ABI }?.identifier
        output.versionCode.set(appVersionCode + abis.indexOf(abi) + 1)
    }
}

kotlin { jvmToolchain(17) }

dependencies {
    implementation(files("libs/androidbridge.aar"))
    implementation(platform("androidx.compose:compose-bom:2026.12.00"))
    implementation("androidx.activity:activity-compose:1.13.1")
    implementation("androidx.appcompat:appcompat:1.8.0")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.11.1")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.11.1")
    implementation("com.journeyapps:zxing-android-embedded:4.3.0")
    implementation("com.squareup.okhttp3:okhttp:5.5.1")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20260814")
    testImplementation("com.squareup.okhttp3:mockwebserver:5.5.1")
    testImplementation("com.squareup.okhttp3:okhttp-tls:5.5.1")
}
