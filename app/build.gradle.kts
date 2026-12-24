plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

val ref = providers.environmentVariable("GITHUB_REF").orNull.orEmpty()
val tagged = ref.startsWith("refs/tags/")
val appVersion = if (tagged) ref.removePrefix("refs/tags/v") else "1.3.0"
require(appVersion.matches(Regex("""(0|[1-9][0-9]{0,5})\.(0|[1-9][0-9]?)\.(0|[1-9][0-9]?)"""))) {
    "Expected a vX.Y.Z tag with minor and patch in 0..99"
}
val parts = appVersion.split('.').map(String::toLong)
val code = parts[0] * 10000 + parts[1] * 100 + parts[2]
require(code in 1L..2_100_000_000L) { "Invalid Android version code" }

fun signingValue(name: String): String? = providers.environmentVariable(name)
    .orElse(providers.gradleProperty(name)).orNull?.takeIf { it.isNotBlank() }

val signingPath = signingValue("ANDROID_KEYSTORE_PATH")
val storePass = signingValue("ANDROID_KEYSTORE_PASSWORD")
val aliasName = signingValue("ANDROID_KEY_ALIAS")
val keyPass = signingValue("ANDROID_KEY_PASSWORD")

android {
    namespace = "com.ggumtak.focuskeeper"
    compileSdk = 37

    defaultConfig {
        applicationId = "com.ggumtak.focuskeeper"
        minSdk = 26
        targetSdk = 37
        versionName = appVersion
        versionCode = code.toInt()
    }

    signingConfigs {
        create("release") {
            storeType = "PKCS12"
            storeFile = signingPath?.let { rootProject.file(it) }
            storePassword = storePass
            keyAlias = aliasName
            keyPassword = keyPass
        }
    }
    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("release")
        }
    }
    testOptions { unitTests.isIncludeAndroidResources = true }
    buildFeatures {
        compose = true
        buildConfig = true
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

// Fail before packaging even if the plugin would otherwise emit an unsigned APK.
val signingReady = listOf(signingPath, storePass, aliasName, keyPass).all { it != null }
tasks.matching { it.name == "preReleaseBuild" }.configureEach {
    doFirst {
        check(signingReady) { "All four ANDROID_* signing settings are required for release" }
    }
}

dependencies {
    implementation(platform("androidx.compose:compose-bom:2025.08.00"))
    implementation("androidx.activity:activity-compose:1.11.0")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.core:core-ktx:1.17.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.16")
}
