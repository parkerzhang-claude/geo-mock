plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

// Fixed signing key so every CI build can upgrade in place. Provided by CI secrets when they exist
// (see .github/workflows/build.yml); without them the release APK is built unsigned.
val keystoreFile: String? = System.getenv("GEO_KEYSTORE_FILE")

android {
    namespace = "io.geosync.mock"
    compileSdk = 35
    defaultConfig {
        applicationId = "io.geosync.mock"
        minSdk = 31
        // Claude 2026-12-04: deliberately < 37 so Android 17 local-network protection does not apply
        // (developer.android.com/privacy-and-security/local-network-permission). Do not declare ACCESS_LOCAL_NETWORK below 37.
        targetSdk = 35
        // 0.4.0 (Claude 2026-12-06 +08): first public source snapshot; no built-in server address.
        versionCode = 12
        versionName = "0.4.0"
    }
    signingConfigs {
        create("fixed") {
            if (keystoreFile != null) {
                storeFile = file(keystoreFile)
                storeType = "pkcs12"
                storePassword = System.getenv("GEO_KEYSTORE_PASS")
                keyAlias = "geomock"
                keyPassword = System.getenv("GEO_KEYSTORE_PASS")
            }
        }
    }
    buildTypes {
        getByName("debug") { if (keystoreFile != null) signingConfig = signingConfigs.getByName("fixed") }
        // Claude 2026-12-04: release (debuggable=false) is what gets installed; same fixed key so it upgrades the debug build in place.
        // No R8/minify on purpose: reflection + Play services would need keep rules; APK size does not matter here.
        getByName("release") {
            isMinifyEnabled = false
            if (keystoreFile != null) signingConfig = signingConfigs.getByName("fixed")
        }
    }
    buildFeatures { compose = true; buildConfig = true }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    kotlinOptions { jvmTarget = "17" }
}

dependencies {
    val bom = platform("androidx.compose:compose-bom:2024.12.01")
    implementation(bom)
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")
    implementation("androidx.datastore:datastore-preferences:1.1.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("androidx.core:core-ktx:1.15.0")
    // Google Play services fused location: mock mode so Google apps (Maps/Earth) stop mixing in real Wi-Fi/cell fixes.
    implementation("com.google.android.gms:play-services-location:21.3.0")
    testImplementation("junit:junit:4.13.2")
}
