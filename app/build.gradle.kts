plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// Minutes since 1970: every build (GitHub or Android Studio) gets a higher number than the one
// before, so phones and apps like Xender treat it as an update.
val buildNumber = (System.currentTimeMillis() / 60_000L).toInt()

android {
    namespace = "com.example.multilinked"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.example.multilinked"
        minSdk = 26
        targetSdk = 34
        versionCode = buildNumber
        versionName = "0.2.$buildNumber"
    }

    // Always sign with the same key (app/debug.keystore) so new builds install
    // over the old app instead of requiring an uninstall first.
    signingConfigs {
        getByName("debug") {
            storeFile = file("debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}

dependencies {
    implementation("com.google.android.gms:play-services-nearby:19.3.0")
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("com.journeyapps:zxing-android-embedded:4.3.0")   // QR show + scan, works offline
}
